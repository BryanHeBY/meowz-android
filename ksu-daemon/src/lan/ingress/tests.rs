//! Never spawn firewall tools or touch host network state. Scripts are
//! inspected here, and the transaction tests inject a per-family kernel.
use super::*;
use std::collections::HashMap;
use FirewallBackend::{Iptables, Nftables};

fn selected() -> Ingress {
    Ingress {
        name: "lxcbr0".into(),
        index: 27,
        sources: vec!["10.10.4.0/24".into(), "fd12:23::/64".into()],
    }
}

fn batches(backends: Backends) -> Vec<Batch> {
    filter::build(
        &[selected()],
        &["46.16.0.0/20".into(), "2404:1::/48".into()],
        7893,
        &DaemonConfig::default(),
        backends,
    )
    .unwrap()
}

#[test]
fn only_selected_forwarded_traffic_reaches_dual_stack_core() {
    let ipt = batches((Some(Iptables), Some(Iptables)));
    for (i, b) in ipt.iter().enumerate() {
        let script = &b.create;
        assert!(script.contains("-A PREROUTING"));
        assert!(
            !script.contains("OUTPUT") && !script.contains("-i lo ") && !script.contains("wlan0")
        );
        let bypass = &script[..script.find("-j TPROXY").unwrap()];
        for guard in [
            "--mark 0x100000/0x100000",
            "--dst-type LOCAL",
            "--ctdir REPLY",
            "--dport 53 ",
            "--dport 1053 ",
            "--dport 67 ",
            "--dport 68 ",
            "--dport 546 ",
            "--dport 547 ",
        ] {
            assert!(bypass.contains(guard), "{guard}");
        }
        let (src, dest, host) = if i == 0 {
            ("10.10.4.0/24", "46.16.0.0/20", "127.0.0.1")
        } else {
            ("fd12:23::/64", "2404:1::/48", "::1")
        };
        assert!(bypass.contains(&format!("-d {dest}")));
        assert!(bypass.contains(&format!("-d {src}")));
        assert_eq!(script.matches("-j TPROXY").count(), 2);
        for proto in ["tcp", "udp"] {
            assert!(script.contains(&format!("-i lxcbr0 -s {src} -p {proto} ")));
        }
        assert!(script.contains(&format!(
            "--on-ip {host} --on-port 7893 --tproxy-mark 0x200000/0x200000"
        )));
    }
    let nft = batches((Some(Nftables), Some(Nftables)));
    for b in &nft {
        let script = &b.create;
        let bypass = &script[..script.find("tproxy to").unwrap()];
        assert!(bypass.contains("fib daddr type local return"));
        assert!(bypass.contains("ct direction reply return"));
        assert!(bypass.contains("udp dport 53 return"));
        assert!(bypass.contains("tcp dport 1053 return"));
        assert!(script.contains("meta mark set meta mark | 0x200000"));
        assert_eq!(script.matches("meta iif 27 iifname \"lxcbr0\"").count(), 2);
        assert!(!script.contains("hook output"));
    }
}

#[test]
fn family_support_and_explicit_sources_are_mandatory() {
    let cfg = DaemonConfig::default();
    assert_eq!(
        filter::build(&[selected()], &[], 7893, &cfg, (Some(Iptables), None))
            .err()
            .unwrap()
            .kind(),
        io::ErrorKind::Unsupported
    );
    let valid =
        |rule| filter::build(&[rule], &[], 7893, &cfg, (Some(Iptables), Some(Nftables))).is_ok();
    for name in ["", "lo", "lxcbr+", "wlan*", "a\nCOMMIT", "-j"] {
        assert!(!valid(Ingress {
            name: name.into(),
            ..selected()
        }));
    }
    for source in ["0.0.0.0/0", "::/0", "127.0.0.0/8", "10.0.0.1/8", "bad"] {
        assert!(!valid(Ingress {
            sources: vec![source.into()],
            ..selected()
        }));
    }
    assert!(!valid(Ingress {
        sources: vec![],
        ..selected()
    }));
    assert!(valid(selected()));
}

#[test]
fn exact_tagged_iptables_swap_refuses_foreign_rules_and_extra_refs() {
    let old = batches((Some(Iptables), Some(Iptables))).remove(0);
    let next = batches((Some(Iptables), Some(Iptables))).remove(0);
    let name = old.owner.name();
    let dump = format!(
        "-P PREROUTING ACCEPT\n-P OUTPUT ACCEPT\n-N external\n-A external -j RETURN\n{}",
        old.create
    );
    let live = platform::ipt_listing(&old.owner, &dump).unwrap().unwrap();
    let tx = platform::transition(Some((&old.owner, live)), Some(&next)).unwrap();
    assert_eq!(tx.matches("COMMIT").count(), 1);
    assert!(tx.contains(&format!("-X {name}\n-N {}", next.owner.name())));
    assert!(!tx.contains("-F ") && !tx.contains("external"));
    assert_eq!(tx.matches("-D ").count(), old.owner.count + 1);
    for invalid in [
        String::new(),
        format!("{dump}-A {name} -j RETURN\n"),
        format!("{dump}-A external -j {name}\n"),
        dump.replace("--comment ", "--comment wrong"),
    ] {
        assert!(platform::ipt_listing(&old.owner, &invalid).is_err());
    }
}

#[test]
fn actual_list_forms_do_not_infer_absence_from_missing_tools_or_truncation() {
    let worlds = batches((Some(Iptables), Some(Nftables)));
    let owner = &worlds[0].owner;
    let policies = "-P PREROUTING ACCEPT\n-P OUTPUT ACCEPT\n";
    let listing = format!("{policies}{}", worlds[0].create);
    let quoted = listing
        .lines()
        .map(|line| {
            if let Some((lhs, rhs)) = line.split_once("--comment ") {
                let (tag, rest) = rhs.split_once(" -j ").unwrap();
                format!("{lhs}--comment \"{tag}\" -j {rest}")
            } else {
                line.to_string()
            }
        })
        .collect::<Vec<_>>()
        .join("\n");
    assert_eq!(
        platform::ipt_listing(owner, &listing).unwrap(),
        platform::ipt_listing(owner, &quoted).unwrap()
    );
    assert!(platform::ipt_listing(owner, policies).unwrap().is_none());
    assert!(platform::ipt_listing(owner, "-P PREROUTING ACCEPT\n").is_err());
    for bad in [
        policies.replace("OUTPUT ACCEPT", "OUTPUT ACC"),
        format!("{policies}-P OUTPUT ACCEPT\n"),
        format!("{policies}unknown truncated entry\n"),
        listing.replacen("--comment ", "--comment \"", 1),
        listing.replacen("-j RETURN", "-j \"RETURN\"", 1),
    ] {
        assert!(platform::ipt_listing(owner, &bad).is_err());
    }
    let nft = &worlds[1].owner;
    assert!(platform::nft_absent(nft, "table ip6 unrelated\n"));
    assert!(!platform::nft_absent(
        nft,
        &format!("table ip6 {}\n", nft.name())
    ));
    assert!(!platform::nft_absent(nft, "nft: not found"));
    assert!(!platform::nft_absent(nft, "table ip unrelated\n"));
}

#[test]
fn nft_requires_marker_and_all_labels_at_read_and_deletion() {
    let old = batches((Some(Iptables), Some(Nftables))).remove(1);
    let name = old.owner.name();
    let mut dump=format!("table ip6 {name} {{\nchain owner_{name} {{\n}}\nchain pre {{\ntype filter hook prerouting priority mangle; policy accept;\n");
    for line in old.create.lines().skip(3) {
        dump.push_str(line.split_once(" pre ").unwrap().1);
        dump.push('\n');
    }
    dump.push_str("}\n}\n");
    let live = platform::nft_listing(&old.owner, &dump).unwrap();
    for invalid in [
        dump.replace("owner_", "stranger_"),
        dump.replace("comment ", ""),
        dump.replace("policy accept", "policy drop"),
    ] {
        assert!(platform::nft_listing(&old.owner, &invalid).is_err());
    }
    let tx = platform::transition(Some((&old.owner, live)), None).unwrap();
    assert_eq!(
        tx,
        format!("delete chain ip6 {name} owner_{name}\ndelete table ip6 {name}\n")
    );
}

#[derive(Default)]
struct Fixture {
    entries: HashMap<Uuid, Vec<String>>,
    swaps: usize,
    fail_v6: bool,
    lost_index: bool,
    unreadable: bool,
}

impl Firewall for Fixture {
    fn index(&self, _: &str) -> io::Result<u32> {
        Ok(if self.lost_index && !self.entries.is_empty() {
            31
        } else {
            27
        })
    }
    fn inspect(&mut self, owner: &Receipt) -> io::Result<Option<Vec<String>>> {
        if self.unreadable {
            return Err(io::Error::other("tool missing"));
        }
        Ok(self.entries.get(&owner.id).cloned())
    }
    fn replace(
        &mut self,
        old: Option<(&Receipt, Vec<String>)>,
        new: Option<&Batch>,
    ) -> io::Result<()> {
        if new.is_some_and(|b| b.owner.v6) && self.fail_v6 {
            return Err(io::Error::other("failure"));
        }
        let swap = old.is_some();
        if let Some((receipt, live)) = old {
            assert_eq!(self.entries.remove(&receipt.id), Some(live));
        }
        if let Some(batch) = new {
            if swap {
                self.swaps += 1;
            }
            self.entries
                .insert(batch.owner.id, vec![batch.create.clone()]);
        }
        Ok(())
    }
}

fn apply(root: &Path, fw: &mut Fixture) -> io::Result<()> {
    update(
        root,
        &[selected()],
        &[],
        7893,
        &DaemonConfig::default(),
        (Some(Iptables), Some(Nftables)),
        fw,
    )
}

#[test]
fn cached_selection_requires_live_confirmed_readback() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    crate::storage::Store::open(root).unwrap();
    let mut fw = Fixture::default();
    assert!(check_live(root, &mut fw).is_err());
    apply(root, &mut fw).unwrap();
    check_live(root, &mut fw).unwrap();
    let mut lease = read(root).unwrap().unwrap();
    let first = lease.items[0].id;
    let original = lease.items[0].seen.take();
    save(root, &lease).unwrap();
    assert!(check_live(root, &mut fw).is_err());
    lease.items[0].seen = original;
    save(root, &lease).unwrap();
    fw.entries.remove(&first);
    assert!(check_live(root, &mut fw).is_err());
    assert_eq!(fw.entries.len(), 1);
    retire(root, &mut fw).unwrap();
    assert!(fw.entries.is_empty() && !pending(root));
}

#[test]
fn staged_journal_rolls_back_both_families_and_recreated_interface() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    crate::storage::Store::open(root).unwrap();
    let mut fw = Fixture::default();
    apply(root, &mut fw).unwrap();
    apply(root, &mut fw).unwrap();
    assert_eq!(fw.swaps, 2);
    assert_eq!(fw.entries.len(), 2);
    fw.fail_v6 = true;
    assert!(apply(root, &mut fw).is_err());
    assert!(fw.entries.is_empty() && !pending(root));
    fw.fail_v6 = false;
    fw.lost_index = true;
    assert!(apply(root, &mut fw).is_err());
    assert!(fw.entries.is_empty() && !pending(root));
}

#[test]
fn crash_recovery_never_infers_absence_from_failed_read_or_stale_boot() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    crate::storage::Store::open(root).unwrap();
    let mut fw = Fixture::default();
    apply(root, &mut fw).unwrap();
    let mut ledger = read(root).unwrap().unwrap();
    ledger.items[0].seen = None;
    save(root, &ledger).unwrap();
    fw.unreadable = true;
    assert!(retire(root, &mut fw).is_err());
    assert!(pending(root));
    fw.unreadable = false;
    ledger.boot = Uuid::new_v4();
    save(root, &ledger).unwrap();
    assert!(retire(root, &mut fw).is_err());
    assert_eq!(fw.entries.len(), 2);
    fw.entries.clear();
    retire(root, &mut fw).unwrap();
    assert!(!pending(root));
    apply(root, &mut fw).unwrap();
    let mut ledger = read(root).unwrap().unwrap();
    ledger.items[0].seen = None;
    save(root, &ledger).unwrap();
    retire(root, &mut fw).unwrap();
    assert!(fw.entries.is_empty() && !pending(root));
}

#[test]
fn changed_live_receipt_or_link_blocks_destructive_recovery() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    crate::storage::Store::open(root).unwrap();
    let mut fw = Fixture::default();
    apply(root, &mut fw).unwrap();
    for rules in fw.entries.values_mut() {
        rules.push("foreign".into());
    }
    assert!(retire(root, &mut fw).is_err());
    assert_eq!(fw.entries.len(), 2);
    assert!(pending(root));
    let path = location(root).unwrap();
    fs::rename(&path, root.join("foreign")).unwrap();
    std::os::unix::fs::symlink(root.join("foreign"), path).unwrap();
    assert!(retire(root, &mut fw).is_err());
    assert_eq!(fw.entries.len(), 2);
}
