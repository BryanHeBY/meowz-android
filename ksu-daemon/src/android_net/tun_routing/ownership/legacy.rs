//! A pre-receipt record names *possible* resources, not their owner.
//! Never sweep by PID, table, mark or chain name. Even after a reboot
//! a different owner could already have installed overlapping selectors.
//! Only archive the original file after a complete, read-only inventory.

mod nft;
mod xtables;
pub(super) use xtables::mangle_listing;

use super::*;
use std::fs::{self, File};
use std::os::unix::fs::OpenOptionsExt;

fn ambiguous() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "incomplete network ownership evidence",
    )
}

fn occupied() -> io::Error {
    io::Error::new(
        io::ErrorKind::AlreadyExists,
        "legacy network selectors occupied",
    )
}

// Older TPROXY and TUN records contain no boot ID. Neither process age nor
// the wall clock can recover one. Inspect the host namespace, then verify
// that neither boot nor namespace changed before moving any record.
pub(super) fn host_scope() -> io::Result<TunScope> {
    let scope = TunScope::current()?;
    if scope.namespace == 0 || scope.namespace != fs::metadata("/proc/1/ns/net")?.ino() {
        return Err(ambiguous());
    }
    Ok(scope)
}

pub(in crate::android_net) fn archive_legacy_tproxy(
    path: &Path,
    state: &OwnedNetworkState,
) -> io::Result<()> {
    if state.tun.is_some() || state.system_proxy.is_some() {
        return Err(ambiguous());
    }
    archive_tproxy_with(path, state, &mut Netlink::open()?, nft::check)
}

pub(super) fn archive_tproxy_with<T: TunOps>(
    path: &Path,
    state: &OwnedNetworkState,
    ops: &mut T,
    nft: impl FnOnce(u32) -> io::Result<()>,
) -> io::Result<()> {
    let rule = state.tproxy.as_ref().ok_or_else(ambiguous)?;
    let root = path.parent().and_then(Path::parent).ok_or_else(ambiguous)?;
    archive(path, state, T::migration_scope, || {
        if crate::tproxy_lease::pending(root) {
            return Err(occupied());
        }
        inspect(ops, rule, true)?;
        nft(rule.intercept_mark)
    })
}

pub(super) fn archive_tun<T: TunOps>(
    path: &Path,
    state: &OwnedNetworkState,
    ops: &mut T,
) -> io::Result<()> {
    let tun = state.tun.as_ref().ok_or_else(ambiguous)?;
    if state.tproxy.is_some() || state.system_proxy.is_some() {
        return Err(ambiguous());
    }
    let rule = OwnedRuleSpec {
        ipv6: tun.ipv6,
        owner_pid: tun.owner_pid,
        route_table: tun.route_table,
        route_rule_priority: tun.route_rule_priority,
        intercept_mark: tun.intercept_mark,
    };
    archive(path, state, T::migration_scope, || {
        inspect(ops, &rule, false)
    })
}

// Always query both families, including when the legacy preference was
// IPv4-only. Netlink::dump validates the kernel sender, sequence, DONE and
// DUMP_INTR. An empty, failed or interrupted policy dump isn't proof.
fn inspect(ops: &mut impl TunOps, rule: &OwnedRuleSpec, tproxy: bool) -> io::Result<()> {
    for v6 in [false, true] {
        let mut rules = RuleMessage::default();
        rules.header.family = family(v6);
        let mut found_family = false;
        for msg in ops.dump(RouteNetlinkMessage::GetRule(rules))? {
            let RouteNetlinkMessage::NewRule(entry) = msg else {
                return Err(ambiguous());
            };
            if entry.header.family != family(v6) {
                continue;
            }
            found_family = true;
            if u32::from(entry.header.table) == rule.route_table
                || entry
                    .attributes
                    .contains(&RuleAttribute::Table(rule.route_table))
                || entry
                    .attributes
                    .contains(&RuleAttribute::Priority(rule.route_rule_priority))
                || entry.attributes.iter().any(|attr| {
                    matches!(attr, RuleAttribute::FwMark(value) if value & rule.intercept_mark != 0)
                        || matches!(attr, RuleAttribute::FwMask(mask) if targets_mark(*mask, rule.intercept_mark))
                })
            {
                return Err(occupied());
            }
        }
        if !found_family {
            return Err(ambiguous());
        }
        let mut routes = RouteMessage::default();
        routes.header.address_family = family(v6);
        for msg in ops.dump(RouteNetlinkMessage::GetRoute(routes))? {
            let RouteNetlinkMessage::NewRoute(route) = msg else {
                return Err(ambiguous());
            };
            if route.header.address_family == family(v6)
                && (u32::from(route.header.table) == rule.route_table
                    || route
                        .attributes
                        .contains(&RouteAttribute::Table(rule.route_table)))
            {
                return Err(occupied());
            }
        }
        check_mangle(&ops.migration_mangle(v6)?, tproxy, rule.intercept_mark)?;
    }
    Ok(())
}

fn check_mangle(list: &str, tproxy: bool, mark: u32) -> io::Result<()> {
    let mut output = false;
    let mut pre = false;
    for line in list.lines() {
        let mut words = line.split_whitespace();
        match (words.next(), words.next(), words.next()) {
            (Some("-P"), Some(chain), Some("ACCEPT" | "DROP")) => {
                output |= chain == "OUTPUT";
                pre |= chain == "PREROUTING";
            }
            (Some("-N"), Some(_), None) | (Some("-A"), Some(_), Some(_)) => (),
            _ => return Err(ambiguous()),
        }
        if line.contains("MZ_TP") || line.contains("MZ_TUN_OUT") || uses_mark(line, mark)? {
            return Err(occupied());
        }
    }
    if !output || (tproxy && !pre) || !list.ends_with('\n') || list.contains('\u{fffd}') {
        return Err(ambiguous());
    }
    Ok(())
}

// A selector can clear our bit alongside other bits, e.g. 0/0x300000.
// The default full-width mask alone does not identify any particular mark.
fn targets_mark(mask: u32, mark: u32) -> bool {
    mask != u32::MAX && mask & mark != 0
}

// A foreign chain can still match, assign or clear our high mark bit.
// Parse numeric arguments, not arbitrary decimal text in a UID or comment.
// Ignore other netd bits and accept both decimal and hexadecimal iptables -S.
fn uses_mark(line: &str, mark: u32) -> io::Result<bool> {
    fn number(s: &str) -> io::Result<u32> {
        match s.strip_prefix("0x").or_else(|| s.strip_prefix("0X")) {
            Some(hex) => u32::from_str_radix(hex, 16),
            None => s.parse(),
        }
        .map_err(|_| ambiguous())
    }
    let mut tokens = line.split_whitespace();
    while let Some(option) = tokens.next() {
        if !matches!(
            option,
            "--mark"
                | "--tproxy-mark"
                | "--set-xmark"
                | "--set-mark"
                | "--or-mark"
                | "--xor-mark"
                | "--and-mark"
        ) {
            continue;
        }
        let mut args = tokens.next().ok_or_else(ambiguous)?.split('/');
        let value = number(args.next().ok_or_else(ambiguous)?)?;
        let mask = args.next().map(number).transpose()?;
        if args.next().is_some() {
            return Err(ambiguous());
        }
        // A full default mask is common for unrelated Android netd actions.
        // A targeted clear, on the other hand, conflicts even with value zero.
        if (option == "--and-mark" && !value & mark != 0)
            || (option != "--and-mark" && value & mark != 0)
            || mask.is_some_and(|m| targets_mark(m, mark))
        {
            return Ok(true);
        }
    }
    Ok(false)
}

fn archive(
    path: &Path,
    expected: &OwnedNetworkState,
    scope: impl Fn() -> io::Result<TunScope>,
    inspect: impl FnOnce() -> io::Result<()>,
) -> io::Result<()> {
    if path.file_name() != Some(std::ffi::OsStr::new("owned_network.json")) {
        return Err(ambiguous());
    }
    let parent = path.parent().ok_or_else(ambiguous)?;
    let dir = File::options()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(parent)?;
    let record = File::options()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let before = record.metadata()?;
    let dir_before = dir.metadata()?;
    // SAFETY: geteuid has no preconditions.
    let uid = unsafe { libc::geteuid() };
    if !before.is_file()
        || before.nlink() != 1
        || before.uid() != uid
        || before.mode() & 0o077 != 0
        || dir_before.uid() != uid
        || dir_before.mode() & 0o022 != 0
    {
        return Err(ambiguous());
    }
    let current = scope()?;
    inspect()?;
    let same = |a: &Metadata, b: &Metadata| {
        a.dev() == b.dev()
            && a.ino() == b.ino()
            && a.ctime() == b.ctime()
            && a.ctime_nsec() == b.ctime_nsec()
    };
    if scope()? != current
        || &load_owned_state(path)? != expected
        || !same(&dir_before, &fs::symlink_metadata(parent)?)
        || !same(&before, &fs::symlink_metadata(path)?)
    {
        return Err(ambiguous());
    }
    // The caller holds daemon.lock in the private data directory. A single
    // no-replace rename commits retirement and retains the exact bytes.
    let dst = std::ffi::CString::new(format!(
        "owned_network.archived-{}-{}.json",
        current.boot,
        uuid::Uuid::new_v4()
    ))
    .map_err(|_| ambiguous())?;
    let fd = dir.as_raw_fd();
    // SAFETY: the directory fd is live and both names are NUL terminated.
    let rc = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            fd,
            c"owned_network.json".as_ptr(),
            fd,
            dst.as_ptr(),
            libc::RENAME_NOREPLACE,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    dir.sync_all()?;
    tracing::info!("archived legacy network state after read-only absence checks");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_actual_mark_operands_conflict_in_other_chains() {
        let policies = "-P OUTPUT ACCEPT\n-P PREROUTING ACCEPT\n";
        for rule in [
            "-m mark --mark 0x200000/0x200000",
            "-j MARK --set-mark 2097152",
            "-j TPROXY --tproxy-mark 0x200001/0x200000",
            "-j MARK --set-xmark 0x0/0x200000",
            "-j MARK --set-xmark 0x0/0x300000",
            "-j TPROXY --tproxy-mark 0x100000/0x300000",
            "-j MARK --or-mark 0x200000",
            "-j MARK --and-mark 0xffdfffff",
            "-j MARK --set-mark broken",
            "-m mark --mark 0x0/0x100000/0x200000",
        ] {
            assert!(
                check_mangle(&format!("{policies}-A OTHER {rule}\n"), true, 0x200000).is_err(),
                "{rule}"
            );
        }
        for rule in [
            "-m owner --uid-owner 2097152 -j MARK --set-xmark 0x40000/0xfffff",
            "-m mark --mark 0x1000/0xffffffff",
        ] {
            assert!(check_mangle(&format!("{policies}-A OUTPUT {rule}\n"), true, 0x200000).is_ok());
        }
        for output in [
            "",
            "-P OUTPUT ACCEPT\n",
            "-P PREROUTING ACCEPT\n-P OUTPUT ACC",
            "bad\n-P OUTPUT ACCEPT\n-P PREROUTING ACCEPT\n",
        ] {
            assert!(check_mangle(output, true, 0x200000).is_err());
        }
    }

    #[test]
    fn replacing_or_rewriting_a_record_during_inspection_blocks_retirement() {
        let dir = tempfile::tempdir().unwrap();
        let path = owned_state_path(dir.path());
        let raw =
            r#"{"tproxy":{"routeTable":251,"routeRulePriority":9600,"interceptMark":2097152}}"#;
        write_text_atomic(&path, raw).unwrap();
        let state = load_owned_state(&path).unwrap();
        assert!(archive(&path, &state, TunScope::current, || {
            write_text_atomic(&path, raw).unwrap();
            Ok(())
        })
        .is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(), raw);
        let newer = raw.replace("9600", "9601");
        assert!(archive(&path, &state, TunScope::current, || fs::write(
            &path, &newer
        ))
        .is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(), newer);
    }

    #[test]
    fn changing_boot_or_namespace_during_inspection_keeps_original() {
        let dir = tempfile::tempdir().unwrap();
        let path = owned_state_path(dir.path());
        mark_tun_owned(dir.path(), &DaemonConfig::default(), true).unwrap();
        let state = load_owned_state(&path).unwrap();
        let original = fs::read(&path).unwrap();
        for boot in [true, false] {
            let sampled = std::cell::Cell::new(false);
            let scope = || {
                let mut current = TunScope::current()?;
                if sampled.replace(true) {
                    if boot {
                        current.boot = uuid::Uuid::new_v4().to_string()
                    } else {
                        current.namespace += 1
                    }
                }
                Ok(current)
            };
            assert!(archive(&path, &state, scope, || Ok(())).is_err());
            assert_eq!(fs::read(&path).unwrap(), original);
        }
    }
}
