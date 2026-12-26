//! Pure, deterministic ingress policy. No DNS redirection: a container uses
//! its own resolver and the TPROXY listener receives the original destination.
use std::{collections::BTreeSet, io};

use ipnet::IpNet;
use meowz_listener::tproxy::FirewallBackend;
use uuid::Uuid;

use super::{Backends, Batch, DaemonConfig, Ingress, Receipt};
use crate::android_net::{default_bypass_cidrs_v4, default_bypass_cidrs_v6};

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "invalid forwarding network policy",
    )
}

fn network(raw: &str) -> io::Result<IpNet> {
    let n: IpNet = raw.parse().map_err(|_| invalid())?;
    if n.addr() != n.network() {
        return Err(invalid());
    }
    Ok(n)
}

pub(super) fn build(
    rules: &[Ingress],
    bypass: &[String],
    port: u16,
    cfg: &DaemonConfig,
    backends: Backends,
) -> io::Result<Vec<Batch>> {
    cfg.validate().map_err(|_| invalid())?;
    if port == 0 || rules.is_empty() {
        return Err(invalid());
    }
    let mut sources = BTreeSet::new();
    for rule in rules {
        if rule.index == 0
            || rule.name.is_empty()
            || rule.name == "lo"
            || rule.name.len() >= libc::IFNAMSIZ
            || rule.name.starts_with('-')
            || !rule
                .name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
            || rule.sources.is_empty()
        {
            return Err(invalid());
        }
        for raw in &rule.sources {
            let net = network(raw)?;
            if net.prefix_len() == 0
                || net.addr().is_loopback()
                || net.addr().is_multicast()
                || net.addr().is_unspecified()
            {
                return Err(invalid());
            }
            sources.insert((&rule.name, rule.index, net));
        }
    }
    // Re-add all special-use ranges even if the local OUTPUT policy carves
    // out fake-IP space. A container's DNS may be independent of Core.
    let mut skip: BTreeSet<IpNet> = default_bypass_cidrs_v4()
        .into_iter()
        .map(IpNet::V4)
        .chain(default_bypass_cidrs_v6().into_iter().map(IpNet::V6))
        .collect();
    for cidr in [
        "192.0.0.0/24",
        "192.0.2.0/24",
        "192.88.99.0/24",
        "198.18.0.0/15",
        "198.51.100.0/24",
        "203.0.113.0/24",
        "2001::/23",
        "2001:db8::/32",
        "2002::/16",
        "3fff::/20",
    ]
    .into_iter()
    .chain(bypass.iter().map(String::as_str))
    {
        skip.insert(network(cidr)?);
    }
    // A client on another selected interface may address a globally
    // numbered LAN prefix. It is still internal traffic.
    skip.extend(sources.iter().map(|(_, _, network)| *network));
    let mut result = Vec::new();
    for (v6, backend) in [(false, backends.0), (true, backends.1)] {
        let mut selected = sources
            .iter()
            .filter(|(_, _, n)| n.addr().is_ipv6() == v6)
            .peekable();
        if selected.peek().is_none() {
            continue;
        }
        let nft = backend.ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::Unsupported,
                "no active Core TPROXY backend for selected family",
            )
        })? == FirewallBackend::Nftables;
        let mut owner = Receipt {
            id: Uuid::new_v4(),
            v6,
            nft,
            count: 0,
            seen: None,
        };
        let name = owner.name();
        let fam = owner.family();
        let mut create = if nft {
            format!("create table {fam} {name}\nadd chain {fam} {name} owner_{name}\nadd chain {fam} {name} pre {{ type filter hook prerouting priority -150; policy accept; }}\n")
        } else {
            format!("-N {name}\n")
        };
        let mut rule = |ipt: String, target: &str, nft_expr: String| {
            let tag = format!("{name}_{}", owner.count);
            owner.count += 1;
            if nft {
                create.push_str(&format!(
                    "add rule {fam} {name} pre {nft_expr} comment \"{tag}\"\n"
                ));
            } else {
                create.push_str(&format!(
                    "-A {name} {ipt} -m comment --comment {tag} -j {target}\n"
                ));
            }
        };
        for mark in [cfg.bypass_mark, cfg.intercept_mark] {
            rule(
                format!("-m mark --mark 0x{mark:x}/0x{mark:x}"),
                "RETURN",
                format!("meta mark & 0x{mark:x} == 0x{mark:x} return"),
            );
        }
        // Address checks and DNS/DHCP exclusions precede *every* interception.
        // Ignore replies to locally originated and already forwarded sessions.
        rule(
            "-m addrtype --dst-type LOCAL".into(),
            "RETURN",
            "fib daddr type local return".into(),
        );
        rule(
            "-m conntrack --ctdir REPLY".into(),
            "RETURN",
            "ct direction reply return".into(),
        );
        for proto in ["tcp", "udp"] {
            for p in [53, 67, 68, 546, 547, 853, 1053, 5353, 5355] {
                rule(
                    format!("-p {proto} -m {proto} --dport {p}"),
                    "RETURN",
                    format!("{proto} dport {p} return"),
                );
            }
        }
        if v6 {
            rule(
                "! -d 2000::/3".into(),
                "RETURN",
                "ip6 daddr != 2000::/3 return".into(),
            );
        }
        for cidr in skip.iter().filter(|n| n.addr().is_ipv6() == v6) {
            rule(
                format!("-d {cidr}"),
                "RETURN",
                format!("{fam} daddr {cidr} return"),
            );
        }
        let (address, endpoint) = if v6 {
            ("::1", "[::1]")
        } else {
            ("127.0.0.1", "127.0.0.1")
        };
        let m = cfg.intercept_mark;
        for (dev, index, src) in selected {
            for proto in ["tcp", "udp"] {
                rule(format!("-i {dev} -s {src} -p {proto}"),
                    &format!("TPROXY --on-ip {address} --on-port {port} --tproxy-mark 0x{m:x}/0x{m:x}"),
                    format!("meta iif {index} iifname \"{dev}\" {fam} saddr {src} meta l4proto {proto} tproxy to {endpoint}:{port} meta mark set meta mark | 0x{m:x} accept"));
            }
        }
        if !nft {
            create.push_str(&format!(
                "-A PREROUTING -m comment --comment {name} -j {name}\n"
            ));
        }
        if owner.count > 65536 {
            return Err(invalid());
        }
        result.push(Batch { owner, create });
    }
    Ok(result)
}
