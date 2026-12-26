//! The exclusive nonpersistent mz0 fd owns its addresses and routes. Closing
//! it drops them even on a crash. Never delete a route by table/ifindex on
//! recovery: both identifiers can already belong to someone else.
//!
//! Policy rules and OUTPUT hooks outlive the fd. Journal each family before
//! creating either object, then after its positive ACK. A lost ACK permits a
//! read-only absence check, never adoption (including after daemon restart).

use super::*;

const CREATE: u16 = NLM_F_CREATE | NLM_F_EXCL | NLM_F_ACK;

trait TunOps {
    fn dump(&mut self, msg: RouteNetlinkMessage) -> io::Result<Vec<RouteNetlinkMessage>>;
    fn request(&mut self, msg: RouteNetlinkMessage, flags: u16) -> io::Result<()>;
    fn mangle(&mut self, v6: bool, args: &[&str]) -> io::Result<String>;
    fn restore(&mut self, v6: bool, script: &str) -> io::Result<()>;
}

impl TunOps for Netlink {
    fn dump(&mut self, msg: RouteNetlinkMessage) -> io::Result<Vec<RouteNetlinkMessage>> {
        self.dump(msg)
    }

    fn request(&mut self, msg: RouteNetlinkMessage, flags: u16) -> io::Result<()> {
        self.request(msg, flags)
    }

    fn mangle(&mut self, v6: bool, args: &[&str]) -> io::Result<String> {
        run_cmd_android_fallback_output(if v6 { "ip6tables" } else { "iptables" }, args)
    }

    fn restore(&mut self, v6: bool, script: &str) -> io::Result<()> {
        run_iptables_restore(
            if v6 {
                "ip6tables-restore"
            } else {
                "iptables-restore"
            },
            script,
        )
    }
}

fn family(v6: bool) -> AddressFamily {
    if v6 {
        AddressFamily::Inet6
    } else {
        AddressFamily::Inet
    }
}

fn conflict(reason: &str) -> io::Error {
    io::Error::new(io::ErrorKind::AlreadyExists, format!("TUN {reason}"))
}

// Create exclusively, never :CHAIN or -F. Both forms can flush a foreign chain
// under --noflush. Tag every body rule and the hook with the same generation.
fn create_batch(chain: &str, rules: &str) -> io::Result<String> {
    let mut batch = format!("*mangle\n-N {chain}\n");
    for line in rules.lines() {
        let (matches, target) = line
            .split_once(" -j ")
            .ok_or_else(|| conflict("malformed rule"))?;
        batch.push_str(&format!(
            "{matches} -m comment --comment meowz-{chain} -j {target}\n"
        ));
    }
    batch.push_str("COMMIT\n");
    Ok(batch)
}

// Accept only the recorded chain, its tagged body and its single OUTPUT hook.
// Parse -S so a truncated read, a duplicate or a foreign jump prevents edits.
fn owned_rules<'a>(chain: &str, listing: &'a str) -> io::Result<Vec<&'a str>> {
    let mut declared = false;
    let mut hook = false;
    let mut policy = false;
    let mut rules = vec![];
    let tag = format!("meowz-{chain}");
    let quoted = format!("\"{tag}\"");
    for line in listing.lines().map(str::trim) {
        if line.starts_with("-P OUTPUT ") {
            policy = true;
        }
        if !line.split_whitespace().any(|s| s == chain) {
            continue;
        }
        if line.strip_prefix("-N ") == Some(chain) && !declared {
            declared = true;
            continue;
        }
        let spec = line
            .strip_prefix("-A ")
            .ok_or_else(|| conflict("unexpected chain reference"))?;
        let (source, args) = spec
            .split_once(' ')
            .ok_or_else(|| conflict("missing arguments"))?;
        let (matches, target) = args
            .split_once(" -j ")
            .ok_or_else(|| conflict("unexpected jump"))?;
        let (prefix, found) = matches
            .split_once("-m comment --comment ")
            .ok_or_else(|| conflict("untagged rule"))?;
        if (!prefix.is_empty() && !prefix.ends_with(' '))
            || prefix.contains('"')
            || (found != tag && found != quoted)
            || target.contains('"')
        {
            return Err(conflict("foreign rule"));
        }
        if source != chain {
            if hook || source != "OUTPUT" || !prefix.is_empty() || target != chain {
                return Err(conflict("unexpected hook"));
            }
            hook = true;
        }
        rules.push(spec);
    }
    if !policy || (declared && (!hook || rules.len() < 2)) || (!declared && !rules.is_empty()) {
        return Err(conflict("incomplete OUTPUT listing"));
    }
    Ok(rules)
}

fn remove_output_chain(ops: &mut impl TunOps, v6: bool, chain: &str) -> io::Result<()> {
    let query = ["-t", "mangle", "-S"];
    let listing = ops.mangle(v6, &query)?;
    let rules = owned_rules(chain, &listing)?;
    if rules.is_empty() {
        return Ok(());
    }
    let mut batch = String::from("*mangle\n");
    for spec in rules {
        batch.push_str(&format!("-D {spec}\n"));
    }
    // A concurrently changed rule makes -D fail. Any new reference or
    // body rule makes -X fail. In both cases COMMIT is not reached.
    batch.push_str(&format!("-X {chain}\nCOMMIT\n"));
    ops.restore(v6, &batch)?;
    if !owned_rules(chain, &ops.mangle(v6, &query)?)?.is_empty() {
        return Err(conflict("OUTPUT chain still present"));
    }
    Ok(())
}

impl OwnedTunSpec {
    fn chain(&self, v6: bool) -> String {
        let name = if v6 { "MZ_TUN_OUT6" } else { "MZ_TUN_OUT4" };
        match self.generation {
            Some(id) => format!("{name}_{id:016x}"),
            None => name.into(),
        }
    }

    fn rule(&self, v6: bool) -> RuleMessage {
        let mut rule = build_rule(
            v6,
            self.route_rule_priority,
            self.intercept_mark,
            self.route_table,
        );
        if let Some(id) = self.generation {
            // A generation-specific protocol narrows the DEL selector. It is
            // never sufficient by itself to authorize a delete.
            rule.attributes
                .push(RuleAttribute::Protocol(RouteProtocol::from(
                    193 + (id % 60) as u8,
                )));
        }
        rule
    }

    fn rules(&self, ops: &mut impl TunOps, v6: bool) -> io::Result<Vec<RuleMessage>> {
        let mut query = RuleMessage::default();
        query.header.family = family(v6);
        let mut has_protocol = false;
        let mut found = Vec::new();
        for msg in ops.dump(RouteNetlinkMessage::GetRule(query))? {
            let RouteNetlinkMessage::NewRule(mut rule) = msg else {
                continue;
            };
            if rule.header.family != family(v6) {
                continue;
            }
            has_protocol |= rule
                .attributes
                .iter()
                .any(|a| matches!(a, RuleAttribute::Protocol(_)));
            if !rule
                .attributes
                .iter()
                .any(|a| matches!(a, RuleAttribute::Table(_)))
            {
                rule.attributes
                    .push(RuleAttribute::Table(rule.header.table.into()));
            }
            if rule
                .attributes
                .contains(&RuleAttribute::Table(self.route_table))
                || rule
                    .attributes
                    .contains(&RuleAttribute::Priority(self.route_rule_priority))
            {
                rule.header.table = 0;
                rule.attributes
                    .retain(|a| !matches!(a, RuleAttribute::SuppressPrefixLen(u32::MAX)));
                found.push(rule);
            }
        }
        if !has_protocol && self.generation.is_some() {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "cannot verify TUN rule protocol",
            ));
        }
        Ok(found)
    }

    fn rule_present(&self, ops: &mut impl TunOps, v6: bool) -> io::Result<bool> {
        let expected = self.rule(v6);
        match self.rules(ops, v6)?.as_slice() {
            [] => Ok(false),
            [actual]
                if actual.header == expected.header
                    && actual.attributes.len() == expected.attributes.len()
                    && expected
                        .attributes
                        .iter()
                        .all(|attr| actual.attributes.contains(attr)) =>
            {
                Ok(true)
            }
            _ => Err(conflict("policy rule changed or ambiguous")),
        }
    }

    fn check_table(
        &self,
        ops: &mut impl TunOps,
        v6: bool,
        expected_oif: Option<u32>,
    ) -> io::Result<()> {
        let mut query = RouteMessage::default();
        query.header.address_family = family(v6);
        let mut matched = false;
        for msg in ops.dump(RouteNetlinkMessage::GetRoute(query))? {
            let RouteNetlinkMessage::NewRoute(route) = msg else {
                continue;
            };
            let table = route
                .attributes
                .iter()
                .find_map(|a| match a {
                    RouteAttribute::Table(id) => Some(*id),
                    _ => None,
                })
                .unwrap_or_else(|| u32::from(route.header.table));
            if route.header.address_family != family(v6) || table != self.route_table {
                continue;
            }
            if matched
                || route.header.destination_prefix_length != 0
                || route.header.source_prefix_length != 0
                || route.header.kind != RouteType::Unicast
                || route.header.protocol != RouteProtocol::Static
                || !expected_oif
                    .is_some_and(|idx| route.attributes.contains(&RouteAttribute::Oif(idx)))
                || route.attributes.iter().any(|attr| {
                    matches!(
                        attr,
                        RouteAttribute::Gateway(_)
                            | RouteAttribute::Via(_)
                            | RouteAttribute::MultiPath(_)
                    )
                })
            {
                return Err(conflict("route table in use"));
            }
            matched = true;
        }
        if expected_oif.is_some() && !matched {
            return Err(conflict("route missing"));
        }
        Ok(())
    }

    fn state(&self, path: &Path) -> io::Result<OwnedNetworkState> {
        let state = load_owned_state(path)?;
        if !state.tun.as_ref().is_some_and(|s| {
            s.generation == self.generation
                && s.owner_pid == self.owner_pid
                && s.scope == self.scope
                && s.route_table == self.route_table
                && s.route_rule_priority == self.route_rule_priority
                && s.intercept_mark == self.intercept_mark
                && s.ipv6 == self.ipv6
        }) {
            return Err(conflict("ownership generation changed"));
        }
        Ok(state)
    }

    fn checkpoint(&mut self, path: &Path, v6: bool, step: TunStep) -> io::Result<()> {
        self.steps[usize::from(v6)] = step;
        let mut state = self.state(path)?;
        state.tun = Some(self.clone());
        save_owned_state(path, &state)
    }

    fn create_rule(&mut self, path: &Path, ops: &mut impl TunOps, v6: bool) -> io::Result<()> {
        self.checkpoint(path, v6, TunStep::CreatingRule)?;
        if let Err(err) = ops.request(RouteNetlinkMessage::NewRule(self.rule(v6)), CREATE) {
            if err.raw_os_error() == Some(libc::EEXIST) {
                self.checkpoint(path, v6, TunStep::Empty)?;
            }
            return Err(err);
        }
        self.checkpoint(path, v6, TunStep::Rule)?;
        if !self.rule_present(ops, v6)? {
            return Err(conflict("policy rule missing"));
        }
        Ok(())
    }

    fn create_output(
        &mut self,
        path: &Path,
        ops: &mut impl TunOps,
        v6: bool,
        script: &str,
    ) -> io::Result<()> {
        self.checkpoint(path, v6, TunStep::CreatingChain)?;
        let chain = self.chain(v6);
        let batch = create_batch(&chain, script)?;
        ops.restore(v6, &batch)?;
        self.checkpoint(path, v6, TunStep::RuleAndChain)?;
        let listing = ops.mangle(v6, &["-t", "mangle", "-S"])?;
        if owned_rules(&chain, &listing)?.len() != script.lines().count() {
            return Err(io::Error::other("TUN OUTPUT hook absent after install"));
        }
        Ok(())
    }

    fn retire_family(&mut self, path: &Path, ops: &mut impl TunOps, v6: bool) -> io::Result<()> {
        let i = usize::from(v6);
        let chain = self.chain(v6);
        if self.generation.is_none() {
            // Legacy records can be retired after a reboot when all old
            // resources have vanished. Never sweep fixed names or rules.
            let listing = ops.mangle(v6, &["-t", "mangle", "-S"])?;
            if !owned_rules(&chain, &listing)?.is_empty() || !self.rules(ops, v6)?.is_empty() {
                return Err(conflict("legacy ownership unconfirmed"));
            }
            return Ok(());
        }
        match self.steps[i] {
            TunStep::RuleAndChain => {
                remove_output_chain(ops, v6, &chain)?;
                self.checkpoint(path, v6, TunStep::Rule)?;
            }
            TunStep::CreatingChain => {
                let listing = ops.mangle(v6, &["-t", "mangle", "-S"])?;
                if !owned_rules(&chain, &listing)?.is_empty() {
                    return Err(conflict("chain creation unconfirmed"));
                }
                self.checkpoint(path, v6, TunStep::Rule)?;
            }
            _ => {}
        }
        if self.steps[i] == TunStep::Empty {
            return Ok(());
        }
        if self.rule_present(ops, v6)? {
            if self.steps[i] != TunStep::Rule {
                return Err(conflict("policy rule creation unconfirmed"));
            }
            ops.request(RouteNetlinkMessage::DelRule(self.rule(v6)), NLM_F_ACK)?;
            if self.rule_present(ops, v6)? {
                return Err(io::Error::other("TUN policy rule still present"));
            }
        }
        self.checkpoint(path, v6, TunStep::Empty)
    }

    fn retire(&mut self, path: &Path, ops: &mut impl TunOps) -> io::Result<()> {
        let mut state = self.state(path)?;
        if let Some(scope) = &self.scope {
            let current = TunScope::current()?;
            if current.boot != scope.boot {
                // No kernel rules survive a reboot. Do not query or delete
                // anything that may have occupied the same selectors since.
                state.tun = None;
                return save_owned_state(path, &state);
            }
            if current.namespace != scope.namespace {
                return Err(conflict("different network namespace"));
            }
        }
        // Try the other family even when one family lost its cleanup ACK.
        let v4 = self.retire_family(path, ops, false);
        if self.ipv6 {
            self.retire_family(path, ops, true)?;
        }
        v4?;
        let mut state = self.state(path)?;
        state.tun = None;
        save_owned_state(path, &state)
    }
}

fn configure_device(
    ops: &mut impl TunOps,
    plan: &TunAddressPlan,
    use_v6: bool,
    idx: u32,
) -> io::Result<()> {
    for v6 in [false, true].into_iter().filter(|&v6| !v6 || use_v6) {
        let (ip, prefix) = if v6 {
            (IpAddr::V6(plan.ipv6_address), plan.ipv6_subnet.prefix_len())
        } else {
            (IpAddr::V4(plan.ipv4_address), plan.ipv4_subnet.prefix_len())
        };
        let mut addr = AddressMessage::default();
        addr.header.family = family(v6);
        addr.header.prefix_len = prefix;
        addr.header.index = idx;
        // Keep configurable TUN prefixes out of the main table. Only packets
        // selected by the UID/mark policy should use the dedicated table.
        addr.attributes.push(AddressAttribute::Flags(
            netlink_packet_route::address::AddressFlags::Noprefixroute,
        ));
        addr.attributes.push(AddressAttribute::Address(ip));
        addr.attributes.push(AddressAttribute::Local(ip));
        ops.request(RouteNetlinkMessage::NewAddress(addr), CREATE)
            .map_err(|e| io::Error::new(e.kind(), format!("TUN {:?} address: {e}", family(v6))))?;
    }
    let mut link = LinkMessage::default();
    link.header.index = idx;
    link.header.flags = LinkFlags::Up;
    link.header.change_mask = LinkFlags::Up;
    link.attributes.push(LinkAttribute::Mtu(u32::from(TUN_MTU)));
    ops.request(RouteNetlinkMessage::SetLink(link), NLM_F_ACK)
}

pub struct KernelTunGuard {
    path: PathBuf,
    spec: OwnedTunSpec,
    torn_down: bool,
}

impl KernelTunGuard {
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn setup(
        data_dir: &Path,
        iface_name: &str,
        plan: &TunAddressPlan,
        use_v6: bool,
        cfg: &DaemonConfig,
        flags: &EffectiveRuntimeFlags,
        uid_filter: &UidFilter,
        bypass: &BypassSnapshot,
    ) -> io::Result<Self> {
        let idx = ifindex(iface_name)?;
        let mut nl = Netlink::open()?;
        let mut guard = Self {
            path: owned_state_path(data_dir),
            spec: mark_tun_owned(data_dir, cfg, use_v6)?,
            torn_down: false,
        };
        guard.install(&mut nl, idx, plan, |chain, v6| {
            render_tun_iptables_script(
                chain,
                v6,
                cfg,
                flags,
                uid_filter,
                &bypass.ifaces,
                &bypass.v4,
                &bypass.v6,
            )
        })?;
        Ok(guard)
    }

    fn install(
        &mut self,
        ops: &mut impl TunOps,
        idx: u32,
        plan: &TunAddressPlan,
        render: impl Fn(&str, bool) -> String,
    ) -> io::Result<()> {
        let families = if self.spec.ipv6 {
            &[false, true][..]
        } else {
            &[false][..]
        };
        for &v6 in families {
            self.spec.check_table(ops, v6, None)?;
            if !self.spec.rules(ops, v6)?.is_empty() {
                return Err(conflict("policy rule occupied"));
            }
        }
        configure_device(ops, plan, self.spec.ipv6, idx)?;
        for &v6 in families {
            let route = build_default_route(v6, self.spec.route_table, idx);
            ops.request(RouteNetlinkMessage::NewRoute(route), CREATE)?;
            self.spec.check_table(ops, v6, Some(idx))?;
            self.spec.create_rule(&self.path, ops, v6)?;
        }
        for &v6 in families {
            let script = render(&self.spec.chain(v6), v6);
            self.spec.create_output(&self.path, ops, v6, &script)?;
        }
        Ok(())
    }

    pub fn teardown(&mut self) -> io::Result<()> {
        if !self.torn_down {
            self.spec.retire(&self.path, &mut Netlink::open()?)?;
            self.torn_down = true;
        }
        Ok(())
    }
}

impl Drop for KernelTunGuard {
    fn drop(&mut self) {
        if let Err(err) = self.teardown() {
            warn!("Retaining TUN cleanup receipts: {err}");
        }
    }
}

pub(in crate::android_net) fn cleanup_stale_tun_rules(
    path: &Path,
    spec: &OwnedTunSpec,
) -> io::Result<()> {
    spec.clone().retire(path, &mut Netlink::open()?)
}

#[cfg(test)]
mod tests;
