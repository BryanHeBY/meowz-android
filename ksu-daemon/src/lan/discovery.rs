//! Inventory only. A suggested kind is a UI label, never permission to bind.
//! Keep the actual host bits (including e.g. 10.244.4.0/16) and ifindex.
//! Re-enumeration on every refresh avoids carrying addresses across renames.

use std::io;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Interface {
    pub name: String,
    pub index: u32,
    pub kind: String,
    pub addresses: Vec<String>,
}

pub(crate) fn discover() -> io::Result<Vec<Interface>> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        linux::stable(crate::android_net::dump_local_interfaces)
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        Err(io::ErrorKind::Unsupported.into())
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
mod linux {
    use super::*;
    use crate::android_net::{is_safe_iface_name, TUN_DEV_NAME};
    use netlink_packet_route::address::{
        AddressAttribute, AddressFlags, AddressMessage, AddressScope,
    };
    use netlink_packet_route::link::{InfoKind, LinkAttribute, LinkFlags, LinkInfo, LinkMessage};
    use netlink_packet_route::{AddressFamily, RouteNetlinkMessage as Msg};
    use std::collections::{BTreeMap, HashSet};
    use std::net::IpAddr;

    fn unstable() -> io::Error {
        io::Error::new(
            io::ErrorKind::WouldBlock,
            "network interface inventory changed or incomplete",
        )
    }

    /// Link and address dumps are separate kernel transactions. Never join a
    /// pre-rebuild interface name to a post-rebuild address on a recycled index.
    /// Compare normalized records only, ignoring counters and lifetimes.
    pub(super) fn stable(
        mut dump: impl FnMut() -> io::Result<Vec<Msg>>,
    ) -> io::Result<Vec<Interface>> {
        let first = inventory(dump()?)?;
        if first != inventory(dump()?)? {
            return Err(unstable());
        }
        Ok(first)
    }

    fn inventory(messages: Vec<Msg>) -> io::Result<Vec<Interface>> {
        let mut links = BTreeMap::new();
        let mut names = HashSet::new();
        for msg in messages {
            match msg {
                Msg::NewLink(link) => {
                    let name = link
                        .attributes
                        .iter()
                        .find_map(|attr| match attr {
                            LinkAttribute::IfName(name) => Some(name.as_str()),
                            _ => None,
                        })
                        .ok_or_else(unstable)?;
                    let index = link.header.index;
                    if index == 0 || !names.insert(name.to_owned()) || links.contains_key(&index) {
                        return Err(unstable());
                    }
                    let entry = classify(name, &link).map(|kind| Interface {
                        name: name.to_owned(),
                        index,
                        kind: kind.to_owned(),
                        addresses: Vec::new(),
                    });
                    links.insert(index, entry);
                }
                Msg::NewAddress(addr) => {
                    // Unknown ifindex means a link appeared between the two dumps.
                    let entry = links.get_mut(&addr.header.index).ok_or_else(unstable)?;
                    if let (Some(interface), Some(address)) = (entry, usable_address(&addr)) {
                        interface.addresses.push(address);
                    }
                }
                _ => return Err(unstable()),
            }
        }
        if links.is_empty() {
            return Err(unstable());
        }
        let mut interfaces: Vec<_> = links.into_values().flatten().collect();
        for interface in &mut interfaces {
            interface.addresses.sort_unstable();
            interface.addresses.dedup();
        }
        // Keep link-up interfaces visible while DHCP / IPv6 DAD runs.
        // The planner reports waiting_address and cannot bind an empty list.
        interfaces.sort_unstable_by(|a, b| a.name.cmp(&b.name));
        Ok(interfaces)
    }

    fn classify(name: &str, link: &LinkMessage) -> Option<&'static str> {
        let flags = link.header.flags;
        if !flags.contains(LinkFlags::Up | LinkFlags::Running)
            || flags.intersects(LinkFlags::Loopback | LinkFlags::Dormant)
            || !is_safe_iface_name(name)
            || name.starts_with(['.', '-'])
            || matches!(name, "lo" | "all" | "default" | TUN_DEV_NAME)
        {
            return None;
        }
        let kind = link.attributes.iter().find_map(|attr| match attr {
            LinkAttribute::LinkInfo(info) => info.iter().find_map(|entry| match entry {
                LinkInfo::Kind(kind) => Some(kind),
                _ => None,
            }),
            _ => None,
        });
        let name = name.to_ascii_lowercase();
        let has = |prefixes: &[&str]| prefixes.iter().any(|p| name.starts_with(p));
        if matches!(kind, Some(InfoKind::RmNet | InfoKind::Wwan | InfoKind::Gtp))
            || has(&[
                "rmnet",
                "rev_rmnet",
                "ccmni",
                "wwan",
                "pdp",
                "clat",
                "v4-",
                "ppp",
                "cell",
                "r_rmnet",
                "ccemni",
                "mhi",
                "qmi",
                "v4rmnet",
                "ims",
                "ipsec",
            ])
        {
            // Keep cellular visible for a clear unavailable reason in the UI.
            return Some("mobile");
        }
        if matches!(
            kind,
            Some(
                InfoKind::Ifb | InfoKind::Dummy | InfoKind::Nlmon | InfoKind::Xfrm | InfoKind::Vrf
            )
        ) || has(&[
            "dummy", "ifb", "sit0", "ip6tnl0", "gre0", "ip_vti", "tunl0", "nlmon", "p2p-dev-",
        ]) {
            return None;
        }
        Some(if has(&["lxc"]) {
            "lxc"
        } else if has(&["zt", "rusttier", "rt"]) {
            "rt"
        } else if has(&["ap", "softap", "swlan", "hotspot", "wlan_ap"]) {
            "hotspot"
        } else if has(&["wlan", "wifi", "wlp"]) {
            "wifi"
        } else {
            "other"
        })
    }

    fn usable_address(addr: &AddressMessage) -> Option<String> {
        let header = &addr.header;
        if header.prefix_len == 0
            || !matches!(header.scope, AddressScope::Universe | AddressScope::Site)
        {
            return None;
        }
        // IFA_ADDRESS on point-to-point devices can identify the remote peer.
        // IFA_LOCAL wins regardless of attribute order, even if unusable.
        let mut local = None;
        let mut peer = None;
        let mut flags = AddressFlags::from_bits_retain(u32::from(header.flags.bits()));
        for attr in &addr.attributes {
            match attr {
                AddressAttribute::Local(ip) => local = Some(*ip),
                AddressAttribute::Address(ip) => peer = Some(*ip),
                AddressAttribute::Flags(value) => flags |= *value,
                AddressAttribute::CacheInfo(info)
                    if info.ifa_valid == 0 || info.ifa_preferred == 0 =>
                {
                    return None
                }
                _ => (),
            }
        }
        if flags.intersects(
            AddressFlags::Tentative
                | AddressFlags::Dadfailed
                | AddressFlags::Deprecated
                | AddressFlags::Optimistic,
        ) {
            return None;
        }
        let ip = local.or(peer)?;
        if ip.is_unspecified() || ip.is_loopback() || ip.is_multicast() {
            return None;
        }
        match ip {
            IpAddr::V4(ip) if header.family == AddressFamily::Inet => {
                let net = ipnet::Ipv4Net::new(ip, header.prefix_len).ok()?;
                if ip.octets()[0] == 0
                    || ip.octets()[0] >= 240
                    || ip.is_link_local()
                    || (header.prefix_len < 31 && (ip == net.network() || ip == net.broadcast()))
                {
                    return None;
                }
            }
            // No zone in this wire format. A link-local literal would be ambiguous.
            IpAddr::V6(ip)
                if header.family == AddressFamily::Inet6
                    && header.prefix_len <= 128
                    && !ip.is_unicast_link_local()
                    && ip.to_ipv4().is_none() =>
            {
                ()
            }
            _ => return None,
        }
        Some(format!("{ip}/{}", header.prefix_len))
    }
    #[cfg(test)]
    mod tests {
        use super::*;

        fn link(name: &str, index: u32) -> Msg {
            let mut link = LinkMessage::default();
            link.header.index = index;
            link.header.flags = LinkFlags::Up | LinkFlags::Running;
            link.attributes.push(LinkAttribute::IfName(name.into()));
            Msg::NewLink(link)
        }

        fn addr(index: u32, literal: &str, prefix: u8) -> AddressMessage {
            let ip = literal.parse::<IpAddr>().unwrap();
            let mut addr = AddressMessage::default();
            addr.header.index = index;
            addr.header.family = if ip.is_ipv4() {
                AddressFamily::Inet
            } else {
                AddressFamily::Inet6
            };
            addr.header.prefix_len = prefix;
            addr.attributes.push(AddressAttribute::Address(ip));
            addr
        }

        #[test]
        fn distinct_networks_keep_host_bits_and_mobile_is_not_custom() {
            for (name, expected) in [
                ("lxcbr0", "lxc"),
                ("wlan0", "wifi"),
                ("ap0", "hotspot"),
                ("ztre4rytxk", "rt"),
                ("lab-br.20", "other"),
                ("rmnet_data0", "mobile"),
                ("ccmni0", "mobile"),
                ("v4-rmnet_data0", "mobile"),
            ] {
                let mut ipv4 = addr(12, "10.244.3.0", 16);
                ipv4.attributes
                    .push(AddressAttribute::Local("10.244.4.0".parse().unwrap()));
                let ipv6 = addr(12, "fd00::42", 64);
                let actual = stable(|| {
                    Ok(vec![
                        link(name, 12),
                        Msg::NewAddress(ipv6.clone()),
                        Msg::NewAddress(ipv4.clone()),
                        Msg::NewAddress(ipv4.clone()),
                    ])
                })
                .unwrap();
                assert_eq!(
                    actual,
                    [Interface {
                        name: name.into(),
                        index: 12,
                        kind: expected.into(),
                        addresses: vec!["10.244.4.0/16".into(), "fd00::42/64".into()]
                    }]
                );
            }
            let Msg::NewLink(mut modem) = link("renamed", 3) else {
                unreachable!()
            };
            modem
                .attributes
                .push(LinkAttribute::LinkInfo(vec![LinkInfo::Kind(
                    InfoKind::RmNet,
                )]));
            assert_eq!(classify("renamed", &modem), Some("mobile"));
        }

        #[test]
        fn unusable_links_and_unsettled_or_special_addresses_are_not_targets() {
            for name in [
                "lo", "mz0", "dummy0", "invalid*", "-flag", ".", "tunl0", "ifb1",
            ] {
                let addresses = vec![link(name, 1), Msg::NewAddress(addr(1, "10.10.4.1", 24))];
                assert!(inventory(addresses).unwrap().is_empty(), "{name}");
            }
            let Msg::NewLink(mut dev) = link("lab", 1) else {
                unreachable!()
            };
            for flags in [
                LinkFlags::Running,
                LinkFlags::Up,
                LinkFlags::Up | LinkFlags::Running | LinkFlags::Loopback,
            ] {
                dev.header.flags = flags;
                assert_eq!(classify("lab", &dev), None);
            }
            for (ip, prefix) in [
                ("127.0.0.1", 8),
                ("0.0.0.0", 32),
                ("10.1.1.255", 24),
                ("224.0.0.1", 24),
                ("::1", 128),
                ("::", 128),
                ("ff02::1", 64),
                ("fe80::1", 64),
                ("::ffff:127.0.0.1", 128),
                ("192.168.1.1", 0),
            ] {
                assert!(usable_address(&addr(1, ip, prefix)).is_none(), "{ip}");
            }
            for flag in [
                AddressFlags::Tentative,
                AddressFlags::Dadfailed,
                AddressFlags::Deprecated,
            ] {
                let mut address = addr(1, "fd00::1", 64);
                address.attributes.push(AddressAttribute::Flags(flag));
                assert!(usable_address(&address).is_none());
            }
        }

        #[test]
        fn hotplug_reindex_rename_and_address_refresh_require_a_stable_pair() {
            let snapshot =
                |name: &str, i, ip: &str| vec![link(name, i), Msg::NewAddress(addr(i, ip, 24))];
            let old = snapshot("lxcbr0", 5, "10.10.4.1");
            for new in [
                snapshot("lxcbr0", 6, "10.10.4.1"),
                snapshot("lxcbr0", 5, "10.10.5.1"),
                snapshot("wlan0", 5, "10.10.4.1"),
                vec![link("lo", 1)],
            ] {
                let mut pair = [old.clone(), new.clone()].into_iter();
                assert_eq!(
                    stable(|| Ok(pair.next().unwrap())).unwrap_err().kind(),
                    io::ErrorKind::WouldBlock
                );
                assert_eq!(stable(|| Ok(new.clone())).unwrap(), inventory(new).unwrap());
            }
            assert!(inventory(vec![
                link("wlan0", 2),
                Msg::NewAddress(addr(1, "10.0.0.1", 24))
            ])
            .is_err());
            assert!(inventory(vec![]).is_err());
            assert!(inventory(vec![link("wlan0", 9)]).unwrap()[0]
                .addresses
                .is_empty());
            assert!(inventory(vec![link("a", 1), link("b", 1)]).is_err());
            assert_eq!(
                stable(|| Err(io::ErrorKind::PermissionDenied.into()))
                    .unwrap_err()
                    .kind(),
                io::ErrorKind::PermissionDenied
            );
        }
    }
}
