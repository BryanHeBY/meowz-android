//! Drive the same install, journal, and recovery code without opening a TUN,
//! netlink socket, or invoking any device command.
use super::*;

#[derive(Default)]
struct Fake {
    routes: Vec<RouteMessage>,
    rules: Vec<RuleMessage>,
    chains: [Option<String>; 2],
    hooks: [bool; 2],
    fail_address6: bool,
    collide_rule: Option<AddressFamily>,
    lose_ack: bool,
    fail_restore6: bool,
    writes: usize,
    retain_output: bool,
    fail_query: bool,
    deleted: Vec<AddressFamily>,
}

impl TunOps for Fake {
    fn migration_scope() -> io::Result<TunScope> {
        TunScope::current()
    }

    fn dump(&mut self, msg: RouteNetlinkMessage) -> io::Result<Vec<RouteNetlinkMessage>> {
        match msg {
            RouteNetlinkMessage::GetRoute(_) => Ok(self
                .routes
                .iter()
                .cloned()
                .map(RouteNetlinkMessage::NewRoute)
                .collect()),
            RouteNetlinkMessage::GetRule(query) => {
                let mut kernel = RuleMessage::default();
                kernel.header.family = query.header.family;
                kernel
                    .attributes
                    .push(RuleAttribute::Protocol(RouteProtocol::Kernel));
                Ok(std::iter::once(kernel)
                    .chain(self.rules.iter().cloned())
                    .map(RouteNetlinkMessage::NewRule)
                    .collect())
            }
            _ => panic!("unexpected dump"),
        }
    }

    fn request(&mut self, msg: RouteNetlinkMessage, flags: u16) -> io::Result<()> {
        self.writes += 1;
        match msg {
            RouteNetlinkMessage::NewAddress(addr) => {
                assert!(addr.attributes.contains(&AddressAttribute::Flags(
                    netlink_packet_route::address::AddressFlags::Noprefixroute
                )));
                assert_eq!(flags, CREATE);
                if self.fail_address6 && addr.header.family == AddressFamily::Inet6 {
                    return Err(io::Error::from_raw_os_error(libc::EADDRNOTAVAIL));
                }
            }
            RouteNetlinkMessage::SetLink(_) => assert_eq!(flags, NLM_F_ACK),
            RouteNetlinkMessage::NewRoute(route) => {
                assert_eq!(flags, CREATE);
                self.routes.push(route);
            }
            RouteNetlinkMessage::NewRule(rule) => {
                assert_eq!(flags, CREATE);
                let family = rule.header.family;
                self.rules.push(rule);
                if self.collide_rule == Some(family) {
                    // A second owner won the race after the empty dump.
                    return Err(io::Error::from_raw_os_error(libc::EEXIST));
                }
                if self.lose_ack {
                    return Err(io::Error::other("lost ACK"));
                }
            }
            RouteNetlinkMessage::DelRule(rule) => {
                assert_eq!(flags, NLM_F_ACK);
                let idx = self.rules.iter().position(|r| r == &rule).unwrap();
                self.deleted.push(rule.header.family);
                self.rules.remove(idx);
            }
            other => panic!("unexpected request {other:?}"),
        }
        Ok(())
    }

    fn mangle(&mut self, v6: bool, args: &[&str]) -> io::Result<String> {
        assert_eq!(args, &["-t", "mangle", "-S"]);
        if self.fail_query {
            return Err(io::Error::other("iptables read failed"));
        }
        let i = usize::from(v6);
        let mut out = String::from("-P OUTPUT ACCEPT\n-P PREROUTING ACCEPT\n-N OTHER\n");
        if let Some(name) = &self.chains[i] {
            out.push_str(&format!("-N {name}\n"));
            if self.hooks[i] {
                out.push_str(&format!(
                    "-A OUTPUT -m comment --comment meowz-{name} -j {name}\n"
                ));
                out.push_str(&format!(
                    "-A {name} -m comment --comment \"meowz-{name}\" -j RETURN\n"
                ));
            }
        }
        Ok(out)
    }

    fn restore(&mut self, v6: bool, script: &str) -> io::Result<()> {
        self.writes += 1;
        assert!(!script.contains("-F "));
        assert!(script.ends_with("COMMIT\n"));
        let i = usize::from(v6);
        if let Some(name) = script.lines().find_map(|line| line.strip_prefix("-N ")) {
            if self.fail_restore6 && v6 {
                return Err(io::Error::other("restore failed"));
            }
            if self.chains[i].is_some() {
                return Err(conflict("chain already exists"));
            }
            assert!(name.len() <= 28);
            assert!(script.contains(&format!(
                "-A OUTPUT -m comment --comment meowz-{name} -j {name}"
            )));
            self.chains[i] = Some(name.to_owned());
            self.hooks[i] = true;
        } else {
            let name = self.chains[i].as_ref().unwrap();
            assert!(script.contains(&format!(
                "-D OUTPUT -m comment --comment meowz-{name} -j {name}"
            )));
            assert!(script.contains(&format!(
                "-D {name} -m comment --comment \"meowz-{name}\" -j RETURN"
            )));
            assert!(script.contains(&format!("-X {name}\n")));
            if !self.retain_output {
                self.chains[i] = None;
                self.hooks[i] = false;
            }
        }
        Ok(())
    }
}

fn guard(dir: &Path, ipv6: bool) -> KernelTunGuard {
    KernelTunGuard {
        path: owned_state_path(dir),
        spec: mark_tun_owned(dir, &DaemonConfig::default(), ipv6).unwrap(),
        // No live Drop in this test: emulate process death and use disk recovery.
        torn_down: true,
    }
}

fn install(guard: &mut KernelTunGuard, ops: &mut Fake) -> io::Result<()> {
    guard.install(ops, 42, &TunAddressPlan::default(), |chain, _| {
        format!("-A {chain} -j RETURN\n-A OUTPUT -j {chain}\n")
    })
}

fn recover(guard: &KernelTunGuard, ops: &mut Fake) -> io::Result<()> {
    load_owned_state(&guard.path)?
        .tun
        .unwrap()
        .retire(&guard.path, ops)
}

#[test]
fn ipv6_address_failure_stops_before_link_and_policy_setup() {
    let dir = tempfile::tempdir().unwrap();
    let mut guard = guard(dir.path(), true);
    let mut ops = Fake {
        fail_address6: true,
        ..Default::default()
    };
    assert!(install(&mut guard, &mut ops)
        .unwrap_err()
        .to_string()
        .contains("Inet6"));
    recover(&guard, &mut ops).unwrap();
    assert_eq!(ops.writes, 2);
    assert!(!guard.path.exists());
}

#[test]
fn occupied_route_or_rule_prevents_writes_to_either_family() {
    for route in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let mut guard = guard(dir.path(), true);
        let mut ops = Fake::default();
        if route {
            ops.routes
                .push(build_default_route(true, guard.spec.route_table, 900));
        } else {
            ops.rules
                .push(build_rule(true, guard.spec.route_rule_priority, 1, 250));
        }
        assert_eq!(
            install(&mut guard, &mut ops).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        recover(&guard, &mut ops).unwrap();
        assert_eq!(ops.writes, 0);
    }
}

#[test]
fn raced_eexist_never_claims_existing_rule_even_when_identical() {
    for family in [AddressFamily::Inet, AddressFamily::Inet6] {
        let dir = tempfile::tempdir().unwrap();
        let mut guard = guard(dir.path(), true);
        let mut ops = Fake {
            collide_rule: Some(family),
            ..Default::default()
        };
        assert_eq!(
            install(&mut guard, &mut ops).unwrap_err().raw_os_error(),
            Some(libc::EEXIST)
        );
        recover(&guard, &mut ops).unwrap();
        assert_eq!(
            ops.rules,
            vec![guard.spec.rule(family == AddressFamily::Inet6)]
        );
        assert!(!ops.deleted.contains(&family));
        assert_eq!(
            ops.deleted.len(),
            usize::from(family == AddressFamily::Inet6)
        );
    }
}

#[test]
fn lost_rule_ack_and_lost_chain_ack_never_authorize_deletion() {
    for rule in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let mut guard = guard(dir.path(), false);
        let mut ops = Fake {
            lose_ack: rule,
            ..Default::default()
        };
        if !rule {
            ops.chains[0] = Some(guard.spec.chain(false));
        }
        assert!(install(&mut guard, &mut ops).is_err());
        let writes = ops.writes;
        assert!(recover(&guard, &mut ops).is_err());
        assert_eq!(ops.writes, writes);
        assert!(guard.path.exists());
        if rule {
            ops.rules.clear();
        } else {
            ops.chains[0] = None;
        }
        recover(&guard, &mut ops).unwrap();
        assert!(!guard.path.exists());
    }
}

#[test]
fn interrupted_dual_stack_install_and_complete_install_both_recover() {
    for fail in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let mut guard = guard(dir.path(), true);
        let mut ops = Fake {
            fail_restore6: fail,
            ..Default::default()
        };
        assert_eq!(install(&mut guard, &mut ops).is_err(), fail);
        assert_eq!(ops.hooks, [true, !fail]);
        // Simulate closing the TUN fd. A replacement table is never swept.
        ops.routes = vec![build_default_route(false, guard.spec.route_table, 900)];
        recover(&guard, &mut ops).unwrap();
        assert!(!guard.path.exists());
        assert_eq!(ops.chains, [None, None]);
        assert!(ops.rules.is_empty());
        assert_eq!(ops.routes.len(), 1);
    }
}

#[test]
fn replaced_rule_and_stale_guard_cannot_remove_other_owners() {
    let dir = tempfile::tempdir().unwrap();
    let mut first = guard(dir.path(), false);
    let mut ops = Fake::default();
    install(&mut first, &mut ops).unwrap();
    ops.rules[0]
        .attributes
        .push(RuleAttribute::Iifname("foreign".into()));
    assert!(recover(&first, &mut ops).is_err());
    assert!(ops.deleted.is_empty());
    assert_eq!(
        load_owned_state(&first.path).unwrap().tun.unwrap().steps[0],
        TunStep::Rule
    );
    ops.rules.clear();
    recover(&first, &mut ops).unwrap();
    let next = guard(dir.path(), false);
    assert_ne!(first.spec.generation, next.spec.generation);
    let writes = ops.writes;
    assert!(first.spec.retire(&first.path, &mut ops).is_err());
    assert_eq!(ops.writes, writes);
    assert_eq!(
        load_owned_state(&next.path).unwrap().tun,
        Some(next.spec.clone())
    );
}

#[test]
fn legacy_fixed_names_and_duplicate_jumps_are_never_swept() {
    let dir = tempfile::tempdir().unwrap();
    let guard = guard(dir.path(), false);
    let mut state = load_owned_state(&guard.path).unwrap();
    state.tun.as_mut().unwrap().generation = None;
    state.tun.as_mut().unwrap().scope = None;
    state.tun.as_mut().unwrap().steps = [TunStep::Legacy; 2];
    save_owned_state(&guard.path, &state).unwrap();
    let mut ops = Fake::default();
    ops.chains[0] = Some("MZ_TUN_OUT4".into());
    assert!(recover(&guard, &mut ops).is_err());
    assert_eq!(ops.writes, 0);
    ops.chains[0] = None;
    recover(&guard, &mut ops).unwrap();
    let listing = "-P OUTPUT ACCEPT\n-N MZ\n-A OUTPUT -m comment --comment meowz-MZ -j MZ\n-A MZ -m comment --comment meowz-MZ -j RETURN";
    assert_eq!(owned_rules("MZ", listing).unwrap().len(), 2);
    for extra in [
        "-A OUTPUT -m comment --comment meowz-MZ -j MZ",
        "-A OTHER -j MZ",
        "-A MZ -j RETURN",
    ] {
        assert!(owned_rules("MZ", &format!("{listing}\n{extra}")).is_err());
    }
    assert!(owned_rules("MZ", "").is_err());
}

#[test]
fn output_chain_cleanup_requires_confirmed_absence() {
    let dir = tempfile::tempdir().unwrap();
    let mut guard = guard(dir.path(), false);
    let mut ops = Fake::default();
    install(&mut guard, &mut ops).unwrap();
    ops.fail_query = true;
    assert!(recover(&guard, &mut ops).is_err());
    ops.fail_query = false;
    ops.retain_output = true;
    assert!(recover(&guard, &mut ops).is_err());
    assert!(guard.path.exists());
    assert!(ops.deleted.is_empty());
    ops.retain_output = false;
    recover(&guard, &mut ops).unwrap();
    assert!(!guard.path.exists());
}

#[test]
fn stale_namespace_and_reboot_do_not_touch_coincident_resources() {
    let dir = tempfile::tempdir().unwrap();
    let mut guard = guard(dir.path(), false);
    let mut ops = Fake::default();
    install(&mut guard, &mut ops).unwrap();
    let writes = ops.writes;
    let mut state = load_owned_state(&guard.path).unwrap();
    state
        .tun
        .as_mut()
        .unwrap()
        .scope
        .as_mut()
        .unwrap()
        .namespace += 1;
    save_owned_state(&guard.path, &state).unwrap();
    assert!(recover(&guard, &mut ops).is_err());
    assert!(guard.path.exists());
    state.tun.as_mut().unwrap().scope.as_mut().unwrap().boot = uuid::Uuid::new_v4().to_string();
    save_owned_state(&guard.path, &state).unwrap();
    let original = std::fs::read(&guard.path).unwrap();
    assert!(recover(&guard, &mut ops).is_err());
    assert_eq!(ops.writes, writes);
    assert_eq!(std::fs::read(&guard.path).unwrap(), original);
    let mut clean = Fake::default();
    recover(&guard, &mut clean).unwrap();
    assert_eq!(clean.writes, 0);
    assert!(!guard.path.exists());
    assert_eq!(archived_bytes(&guard.path), [original]);
}

#[test]
fn generation_without_steps_never_decodes_as_a_clean_lease() {
    let dir = tempfile::tempdir().unwrap();
    let guard = guard(dir.path(), false);
    let mut state = serde_json::to_value(load_owned_state(&guard.path).unwrap()).unwrap();
    state["tun"].as_object_mut().unwrap().remove("steps");
    std::fs::write(&guard.path, state.to_string()).unwrap();
    assert!(load_owned_state(&guard.path).is_err());
}

fn archived_bytes(path: &Path) -> Vec<Vec<u8>> {
    std::fs::read_dir(path.parent().unwrap())
        .unwrap()
        .filter_map(|entry| {
            let file = entry.unwrap();
            file.file_name()
                .to_string_lossy()
                .starts_with("owned_network.archived-")
                .then(|| std::fs::read(file.path()).unwrap())
        })
        .collect()
}

#[test]
fn legacy_tproxy_pid_never_authorizes_a_firewall_sweep() {
    let dir = tempfile::tempdir().unwrap();
    let path = owned_state_path(dir.path());
    // Actual pre-journal shape. This PID is intentionally live and ipv6 is
    // disabled. Neither fact can replace both families' absence checks.
    let raw = format!(
        r#"{{"tproxy":{{"ownerPid":{},"routeTable":251,"routeRulePriority":9600,"interceptMark":2097152,"ipv6":false}}}}"#,
        std::process::id()
    );
    write_text_atomic(&path, &raw).unwrap();
    let state = load_owned_state(&path).unwrap();
    let assert_blocked = |mut ops: Fake, nft| {
        assert!(legacy::archive_tproxy_with(&path, &state, &mut ops, |_| nft).is_err());
        assert_eq!(ops.writes, 0);
        assert_eq!(std::fs::read_to_string(&path).unwrap(), raw);
        assert_eq!(pending_cleanup(dir.path()), ["tproxy"]);
        assert!(archived_bytes(&path).is_empty());
    };
    for v6 in [false, true] {
        let mut combined = build_rule(v6, 9498, 0x100000, 250);
        for attr in &mut combined.attributes {
            if let RuleAttribute::FwMask(mask) = attr {
                *mask = 0x300000;
            }
        }
        for rule in [
            combined,
            build_rule(v6, 9600, 0x400000, 252),
            build_rule(v6, 11000, 0x200000, 252),
            build_rule(v6, 11000, 0x400000, 251),
        ] {
            assert_blocked(
                Fake {
                    rules: vec![rule],
                    ..Default::default()
                },
                Ok(()),
            );
        }
        assert_blocked(
            Fake {
                routes: vec![build_default_route(v6, 251, 8)],
                ..Default::default()
            },
            Ok(()),
        );
        for prefix in ["MZ_TPO", "MZ_TPP", "MZ_TPM", "MZ_TPD", "MZ_TPL", "MZ_TPE"] {
            let mut ops = Fake::default();
            ops.chains[usize::from(v6)] = Some(format!("{prefix}_42_1"));
            assert_blocked(ops, Ok(()));
        }
    }
    assert_blocked(
        Fake {
            fail_query: true,
            ..Default::default()
        },
        Ok(()),
    );
    assert_blocked(Fake::default(), Err(io::ErrorKind::AlreadyExists.into()));
    assert_blocked(Fake::default(), Err(io::ErrorKind::PermissionDenied.into()));
    let mut ops = Fake::default();
    ops.rules.push(build_rule(false, 9498, 0x400000, 250));
    ops.routes.push(build_default_route(true, 250, 5));
    legacy::archive_tproxy_with(&path, &state, &mut ops, |mark| {
        assert_eq!(mark, 0x200000);
        Ok(())
    })
    .unwrap();
    assert_eq!(ops.writes, 0);
    assert!(!path.exists());
    assert!(pending_cleanup(dir.path()).is_empty());
    // Simulate an upgrade immediately followed by the next boot.
    cleanup_owned_network_state(dir.path(), &DaemonConfig::default()).unwrap();
    assert_eq!(archived_bytes(&path), [raw.into_bytes()]);
}
