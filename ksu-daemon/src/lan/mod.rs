//! KSU owns only ingress selection and host socket lifetime. Core owns
//! proxy authentication, HTTP/CONNECT, routing, DNS and the TPROXY listeners.
pub(crate) mod discovery;
mod explicit;
pub(crate) mod ingress;

use crate::{
    android_net::{is_safe_iface_name, BypassSnapshot, TUN_DEV_NAME},
    protocol::{KsuProxyMode, KsuSettingsDto, LanSelection, LanStatus},
    storage::DaemonConfig,
};
use discovery::Interface;
use explicit::{Binding, Listener};
use ingress::Ingress;
use ipnet::IpNet;
use meowz_listener::tproxy::FirewallBackend;
use meowz_tunnel::DirectBypassPredicate;
use parking_lot::RwLock;
use std::{collections::HashSet, net::IpAddr, path::Path, sync::Arc};

type Backends = (Option<FirewallBackend>, Option<FirewallBackend>);

pub(crate) fn validate(entries: &mut [LanSelection]) -> Result<(), &'static str> {
    let mut names = HashSet::new();
    for e in entries.iter_mut() {
        if !is_safe_iface_name(&e.name)
            || matches!(e.name.as_str(), "lo" | TUN_DEV_NAME | "." | "..")
            || e.name.starts_with('-')
            || !names.insert(e.name.clone())
        {
            return Err("Invalid or duplicate LAN interface");
        }
        for raw in &mut e.sources {
            let net = raw
                .trim()
                .parse::<IpNet>()
                .map_err(|_| "Invalid source CIDR")?
                .trunc();
            let addr = net.addr();
            if net.prefix_len() == 0
                || addr.is_unspecified()
                || addr.is_loopback()
                || addr.is_multicast()
                || matches!(addr,IpAddr::V6(v6) if v6.to_ipv4_mapped().is_some())
            {
                return Err("Invalid LAN source range");
            }
            *raw = net.to_string();
        }
        e.sources.sort();
        e.sources.dedup();
    }
    entries.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(())
}

fn choices<'a>(on: bool, list: &'a [LanSelection], name: &str) -> Option<&'a LanSelection> {
    on.then(|| list.iter().find(|s| s.name == name)).flatten()
}

fn sources(link: &Interface, selection: &LanSelection) -> Vec<IpNet> {
    // Invalid stored input must not turn into a default-allow list.
    let mut checked = selection.clone();
    if validate(std::slice::from_mut(&mut checked)).is_err() {
        return vec![];
    }
    let mut nets: Vec<_> = if checked.sources.is_empty() {
        &link.addresses
    } else {
        &checked.sources
    }
    .iter()
    .filter_map(|c| c.parse::<IpNet>().ok())
    .map(|p| p.trunc())
    .collect();
    nets.sort();
    nets.dedup();
    nets
}

fn inventory(links: &[Interface], s: &KsuSettingsDto) -> Vec<LanStatus> {
    let mut rows: Vec<_> = links
        .iter()
        .map(|link| LanStatus {
            name: link.name.clone(),
            kind: link.kind.clone(),
            index: link.index,
            addresses: link.addresses.clone(),
            ..Default::default()
        })
        .collect();
    for selection in s.lan_interfaces.iter().chain(&s.forward_interfaces) {
        if !rows.iter().any(|row| row.name == selection.name) {
            rows.push(LanStatus {
                name: selection.name.clone(),
                kind: "other".into(),
                ..Default::default()
            });
        }
    }
    for row in &mut rows {
        let reason = if row.index == 0 {
            "waiting_interface"
        } else if row.kind == "mobile" {
            "unsupported_interface"
        } else if row.addresses.is_empty() {
            "waiting_address"
        } else {
            "not_running"
        };
        if choices(s.allow_lan, &s.lan_interfaces, &row.name).is_some() {
            row.explicit_error = reason.into();
        }
        if choices(s.forward_enabled, &s.forward_interfaces, &row.name).is_some() {
            row.forward_error = if s.mode != KsuProxyMode::Tproxy {
                "unsupported_mode"
            } else {
                reason
            }
            .into();
        }
    }
    rows
}

pub(crate) fn inactive(links: &[Interface], s: &KsuSettingsDto) -> Vec<LanStatus> {
    inventory(links, s)
}

#[derive(Default)]
struct Plan {
    rows: Vec<LanStatus>,
    bindings: Vec<Binding>,
    rules: Vec<Ingress>,
    skip: Vec<String>,
}

fn plan(links: &[Interface], s: &KsuSettingsDto, backends: Backends) -> Plan {
    let mut p = Plan {
        rows: inventory(links, s),
        ..Default::default()
    };
    for (link, row) in links.iter().zip(&mut p.rows) {
        let addrs: Vec<_> = link
            .addresses
            .iter()
            .filter_map(|c| c.parse::<IpNet>().ok())
            .collect();
        p.skip.extend(addrs.iter().map(|n| n.trunc().to_string()));
        if link.index == 0 || link.kind == "mobile" || addrs.is_empty() {
            continue;
        }
        if let Some(sel) = choices(
            s.allow_lan && s.mixed_port != 0,
            &s.lan_interfaces,
            &link.name,
        ) {
            let nets = sources(link, sel);
            row.explicit_error = "unsupported_family".into();
            for addr in &addrs {
                let b = Binding::selected(link, addr.addr(), s.mixed_port, &nets);
                if !b.sources.is_empty() {
                    p.bindings.push(b);
                    row.explicit_error.clear();
                }
            }
        }
        if s.mode != KsuProxyMode::Tproxy {
            continue;
        }
        if let Some(sel) = choices(s.forward_enabled, &s.forward_interfaces, &link.name) {
            let mut nets = sources(link, sel);
            let total = nets.len();
            nets.retain(|net| {
                let v6 = net.addr().is_ipv6();
                (if v6 {
                    backends.1.is_some()
                } else {
                    backends.0.is_some()
                }) && addrs.iter().any(|n| n.addr().is_ipv6() == v6)
            });
            row.forward_error = if total == 0 || nets.len() != total {
                "unsupported_family".into()
            } else {
                String::new()
            };
            if !nets.is_empty() {
                p.rules.push(Ingress {
                    name: link.name.clone(),
                    index: link.index,
                    sources: nets.iter().map(ToString::to_string).collect(),
                });
            }
        }
    }
    p
}

// A forwarded packet has no local app UID. Never turn "no owner" into a
// general exemption: the listener, installed source and non-local origin
// must match. Locally generated traffic keeps the existing per-app policy.
#[derive(Clone, Default)]
pub(crate) struct Origins(Arc<RwLock<Forwarded>>);
#[derive(Default)]
struct Forwarded {
    local: HashSet<IpAddr>,
    sources: Vec<IpNet>,
}
impl Origins {
    pub fn wrap(&self, policy: Option<DirectBypassPredicate>) -> Option<DirectBypassPredicate> {
        let inner = policy?;
        let shared = self.0.clone();
        Some(Arc::new(move |m| {
            if m.in_name == "ksu-lan-http" {
                return false;
            }
            if matches!(m.in_name.as_str(), "ksu-tproxy-v4" | "ksu-tproxy-v6") {
                if let Some(ip) = m.src_ip {
                    let fw = shared.read();
                    if !fw.local.contains(&ip) && fw.sources.iter().any(|net| net.contains(&ip)) {
                        return false;
                    }
                }
            }
            inner(m)
        }))
    }
}

#[derive(PartialEq, Eq)]
struct Applied {
    rules: Vec<Ingress>,
    bypass: Vec<String>,
    backends: Backends,
}

/// Installation failures belong to one card. A healthy active forwarding
/// lease is also present on disk, so the mere existence of a receipt never
/// implies that an unrelated listener failure requires a global stop.
#[derive(Debug, Default, Clone, Copy)]
pub(crate) struct Refresh {
    pub explicit_failed: bool,
    pub forward_failed: bool,
    pub withdrawal_pending: bool,
}

impl Refresh {
    /// Restore only a changed, failed enable/edit. A user's Off operation
    /// remains authoritative even when a different part of a batch fails.
    pub fn rollback(
        self,
        before: &KsuSettingsDto,
        desired: &KsuSettingsDto,
    ) -> Option<KsuSettingsDto> {
        let mut restored = desired.clone();
        if self.explicit_failed && desired.allow_lan {
            restored.allow_lan = before.allow_lan;
            restored.lan_interfaces.clone_from(&before.lan_interfaces);
        }
        if self.forward_failed && desired.forward_enabled {
            restored.forward_enabled = before.forward_enabled;
            restored
                .forward_interfaces
                .clone_from(&before.forward_interfaces);
        }
        (restored != *desired).then_some(restored)
    }
}

pub(crate) struct Runtime {
    ctx: explicit::Context,
    pub origins: Origins,
    listeners: Vec<Listener>,
    applied: Option<Applied>,
    pub rows: Vec<LanStatus>,
    pub settings: KsuSettingsDto,
}

impl Runtime {
    pub fn new(
        settings: &KsuSettingsDto,
        origins: Origins,
        tunnel: meowz_tunnel::Tunnel,
        auth: Arc<meowz_common::AuthConfig>,
        acl: Arc<meowz_common::LanAcl>,
    ) -> Self {
        Self {
            ctx: explicit::Context { auth, acl, tunnel },
            origins,
            listeners: vec![],
            applied: None,
            rows: vec![],
            settings: settings.clone(),
        }
    }
    pub async fn stop(&mut self, root: &Path) -> std::io::Result<()> {
        let result = ingress::cleanup(root);
        self.applied = None;
        *self.origins.0.write() = Default::default();
        for listener in self.listeners.drain(..) {
            listener.retire().await;
        }
        self.rows.clear();
        result
    }

    /// Called under the engine lifecycle lock. Only confirmed bindings and
    /// firewall commits enter the status snapshot. Loss of the inventory
    /// withdraws both features; durable user selections remain unchanged.
    pub async fn refresh(
        &mut self,
        root: &Path,
        cfg: &DaemonConfig,
        bypass: &BypassSnapshot,
        backends: Backends,
        links: Vec<Interface>,
    ) -> Refresh {
        let mut p = plan(&links, &self.settings, backends);
        let mut keep = vec![];
        for l in self.listeners.drain(..) {
            if l.alive() && p.bindings.contains(&l.spec) {
                keep.push(l)
            } else {
                l.retire().await;
            }
        }
        self.listeners = keep;
        let mut result = Refresh::default();
        for spec in p.bindings {
            let row = p
                .rows
                .iter_mut()
                .find(|r| r.name == spec.name)
                .expect("planned row");
            if !self.listeners.iter().any(|l| l.spec == spec) {
                match Listener::install(spec.clone(), self.ctx.clone()) {
                    Ok(l) => self.listeners.push(l),
                    Err(e) => {
                        tracing::warn!(stage="lan_bind",kind=?e.kind(),"LAN listener unavailable");
                        row.explicit_error = "bind_failed".into();
                        result.explicit_failed = true;
                        continue;
                    }
                }
            }
            row.listening.push(spec.address.to_string());
        }
        p.skip.extend(bypass.lan_exemptions());
        p.skip.sort();
        p.skip.dedup();
        let installed = Applied {
            rules: p.rules,
            bypass: p.skip,
            backends,
        };
        if self.applied.as_ref() != Some(&installed)
            || (!installed.rules.is_empty() && ingress::verify_active(root).is_err())
        {
            let attempt = if installed.rules.is_empty() {
                ingress::cleanup(root)
            } else {
                ingress::reconcile(
                    root,
                    &installed.rules,
                    &installed.bypass,
                    self.settings.tproxy_port,
                    cfg,
                    backends,
                )
            };
            match attempt {
                Ok(()) => self.applied = Some(installed),
                Err(err) => {
                    tracing::warn!(stage="lan_forward",kind=?err.kind(),"Ingress reconciliation failed");
                    result.forward_failed = true;
                    if ingress::cleanup(root).is_err() {
                        result.withdrawal_pending = true;
                        tracing::warn!("Ingress retirement not confirmed");
                    }
                    self.applied = None;
                    *self.origins.0.write() = Default::default();
                }
            }
        }
        if let Some(active) = &self.applied {
            *self.origins.0.write() = Forwarded {
                local: links
                    .iter()
                    .flat_map(|l| l.addresses.iter())
                    .filter_map(|c| c.parse::<IpNet>().ok())
                    .map(|n| n.addr())
                    .collect(),
                sources: active
                    .rules
                    .iter()
                    .flat_map(|i| &i.sources)
                    .filter_map(|s| s.parse().ok())
                    .collect(),
            };
        }
        for row in &mut p.rows {
            if choices(
                self.settings.forward_enabled,
                &self.settings.forward_interfaces,
                &row.name,
            )
            .is_some()
            {
                row.forwarding = self
                    .applied
                    .as_ref()
                    .is_some_and(|a| a.rules.iter().any(|r| r.name == row.name));
                if self.applied.is_none() {
                    row.forward_error = "firewall_failed".into();
                }
            }
        }
        self.rows = p.rows;
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{android_net::mixed_bind_addr, protocol::KsuSettingsPatch, storage::Store};
    use serde_json::json;

    fn link(name: &str, index: u32, kind: &str, ip: &str) -> Interface {
        Interface {
            name: name.into(),
            index,
            kind: kind.into(),
            addresses: vec![ip.into()],
        }
    }
    fn selected(name: &str) -> LanSelection {
        LanSelection {
            name: name.into(),
            sources: vec![],
        }
    }
    fn v4() -> Backends {
        (Some(FirewallBackend::Iptables), None)
    }

    #[test]
    fn a_failure_on_one_card_never_reactivates_the_other() {
        let before = KsuSettingsDto {
            allow_lan: true,
            forward_enabled: true,
            lan_interfaces: vec![selected("br0")],
            forward_interfaces: vec![selected("br0")],
            ..Default::default()
        };
        for explicit_failed in [true, false] {
            let result = Refresh {
                explicit_failed,
                forward_failed: !explicit_failed,
                ..Default::default()
            };
            let mut desired = before.clone();
            desired.allow_lan = explicit_failed;
            desired.forward_enabled = !explicit_failed;
            // The existing failed feature was not edited. The other one stopped.
            assert_eq!(result.rollback(&before, &desired), None);
            assert!(!result.withdrawal_pending);
            // A batch also modifies the failing feature and an unrelated preference.
            desired.route_mode = Some("global".into());
            if explicit_failed {
                desired.lan_interfaces = vec![selected("new0")];
            } else {
                desired.forward_interfaces = vec![selected("new1")];
            }
            let restored = result.rollback(&before, &desired).unwrap();
            assert_eq!(restored.allow_lan, desired.allow_lan);
            assert_eq!(restored.forward_enabled, desired.forward_enabled);
            assert_eq!(restored.route_mode, desired.route_mode);
            assert_eq!(restored.lan_interfaces, before.lan_interfaces);
            assert_eq!(restored.forward_interfaces, before.forward_interfaces);
        }
    }

    #[test]
    fn failed_withdrawal_is_pending_and_never_reenables_forwarding() {
        let before = KsuSettingsDto {
            forward_enabled: true,
            forward_interfaces: vec![selected("br0")],
            ..Default::default()
        };
        let desired = KsuSettingsDto {
            forward_enabled: false,
            ..before.clone()
        };
        let failure = Refresh {
            forward_failed: true,
            withdrawal_pending: true,
            ..Default::default()
        };
        assert!(failure.rollback(&before, &desired).is_none());
        assert!(failure.withdrawal_pending);
    }

    #[test]
    fn saved_legacy_true_never_becomes_a_wildcard_or_selects_new_interfaces() {
        for (settings, port) in [
            (json!({"allowLan": true}), 7895),
            (json!({"allowLan": true, "mixedPort": 7890}), 7890),
        ] {
            let old: KsuSettingsDto = serde_json::from_value(settings).unwrap();
            assert!(old.allow_lan);
            assert_eq!(
                mixed_bind_addr(&old),
                format!("127.0.0.1:{port}").parse().unwrap()
            );
            let planned = plan(&[link("wlan0", 7, "wifi", "10.0.0.4/24")], &old, v4());
            assert!(planned.bindings.is_empty() && planned.rules.is_empty());
        }
    }

    #[test]
    fn lxc_only_rebinds_on_rebuild_and_never_falls_back_to_wifi_or_cellular() {
        let mut s = KsuSettingsDto {
            allow_lan: true,
            lan_interfaces: vec![selected("lxcbr0")],
            ..Default::default()
        };
        let wifi = link("wlan0", 4, "wifi", "10.10.10.15/24");
        let lxc = link("lxcbr0", 8, "lxc", "10.10.4.1/24");
        let links = [wifi.clone(), lxc.clone()];
        let first = plan(&links, &s, v4());
        assert_eq!(first.bindings.len(), 1);
        assert_eq!(first.bindings[0].address.to_string(), "10.10.4.1");
        assert_eq!(first.bindings[0].sources[0].to_string(), "10.10.4.0/24");
        assert!(first.rules.is_empty() && first.rows[1].listening.is_empty());
        let gone = plan(&[wifi], &s, v4());
        assert_eq!(gone.rows[1].explicit_error, "waiting_interface");
        assert!(gone.bindings.is_empty());
        let next = plan(&[link("lxcbr0", 72, "lxc", "10.10.5.1/24")], &s, v4());
        assert_eq!(next.bindings[0].index, 72);
        assert_ne!(next.bindings[0], first.bindings[0]);
        s.forward_enabled = true;
        s.forward_interfaces = vec![selected("lxcbr0")];
        let mobile = plan(&[link("lxcbr0", 99, "mobile", "10.10.4.1/24")], &s, v4());
        assert!(mobile.rules.is_empty() && mobile.bindings.is_empty());
        assert_eq!(mobile.rows[0].explicit_error, "unsupported_interface");
        s.allow_lan = false;
        let forwarded = plan(&links, &s, v4());
        assert!(forwarded.bindings.is_empty());
        assert_eq!(forwarded.rules.len(), 1);
        assert_eq!(forwarded.rules[0].name, "lxcbr0");
        for mode in [KsuProxyMode::SystemProxy, KsuProxyMode::Tun] {
            s.mode = mode;
            let off = plan(&links, &s, v4());
            assert!(off.rules.is_empty());
            assert_eq!(off.rows[1].forward_error, "unsupported_mode");
        }
    }

    #[test]
    fn dual_stack_never_silently_claims_the_unsupported_family() {
        let mut l = link("lxcbr0", 5, "lxc", "10.10.4.1/24");
        l.addresses.push("fd12:4::1/64".into());
        let both = KsuSettingsDto {
            allow_lan: true,
            lan_interfaces: vec![selected("lxcbr0")],
            forward_enabled: true,
            forward_interfaces: vec![selected("lxcbr0")],
            ..Default::default()
        };
        let links = [l];
        let partial = plan(&links, &both, v4());
        assert_eq!(partial.rules[0].sources, ["10.10.4.0/24"]);
        assert_eq!(partial.rows[0].forward_error, "unsupported_family");
        let full = plan(&links, &both, (v4().0, Some(FirewallBackend::Nftables)));
        assert_eq!(full.bindings.len(), 2);
        assert_eq!(full.rules[0].sources.len(), 2);
        assert!(full.rows[0].forward_error.is_empty());
    }

    #[test]
    fn source_acl_and_generation_protect_both_switches() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let post = |v| store.patch_settings(serde_json::from_value::<KsuSettingsPatch>(v).unwrap());
        for bad in [
            json!({"explicitEnabled":true}),
            json!({"expectedRevision":1,"allowLan":true}),
            json!({"expectedRevision":1,"explicitEnabled":true}),
            json!({"expectedRevision":1,"forwardEnabled":true,"forwardInterfaces":[{"name":"lo"}]}),
        ] {
            assert!(post(bad).is_err());
        }
        for cidr in ["::/0", "0.0.0.0/0", "127.0.0.1/32", "10.0.0.1", "hostname"] {
            assert!(post(json!({"expectedRevision":1,"explicitEnabled":true,"lanInterfaces":[{"name":"lxcbr0","sources":[cidr]}]})).is_err());
        }
        let (new,old)=post(json!({"expectedRevision":1,"explicitEnabled":true,"lanInterfaces":[{"name":"lxcbr0","sources":["10.10.4.2/24"]}]})).unwrap();
        assert_eq!(new.settings.lan_interfaces[0].sources, ["10.10.4.0/24"]);
        assert!(new.settings.allow_lan && !new.settings.forward_enabled);
        assert!(post(json!({"expectedRevision":1,"explicitEnabled":false})).is_err());
        store.revert_settings(new.revision, old.clone()).unwrap();
        assert_eq!(store.load_settings().unwrap().settings, old);
        assert!(store.revert_settings(new.revision, old).is_err());
    }

    #[test]
    fn local_uid_filter_never_claims_an_authorized_forwarded_client() {
        let origins = Origins::default();
        let policy = origins.wrap(Some(Arc::new(|_| true))).unwrap();
        let mut m = meowz_common::Metadata {
            in_name: "ksu-tproxy-v4".into(),
            src_ip: Some("10.10.4.2".parse().unwrap()),
            ..Default::default()
        };
        assert!(policy(&m));
        *origins.0.write() = Forwarded {
            local: ["10.10.4.1".parse().unwrap()].into(),
            sources: vec!["10.10.4.0/24".parse().unwrap()],
        };
        assert!(!policy(&m));
        m.src_ip = Some("10.10.4.1".parse().unwrap());
        assert!(policy(&m));
        m.src_ip = Some("10.10.4.2".parse().unwrap());
        m.in_name = "ksu-mixed".into();
        assert!(policy(&m));
        m.in_name = "ksu-lan-http".into();
        assert!(!policy(&m));
    }
}
