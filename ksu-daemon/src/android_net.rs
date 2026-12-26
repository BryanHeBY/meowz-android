//! Android & Linux root data-plane helpers:
//! - High-bit `SO_MARK` protector preserving Android `netd` low 20 bits
//! - `NETLINK_SOCK_DIAG` + `/proc/net/*` socket owner lookup + `/data/system/packages.list`
//! - `DirectBypassPredicate` and `UidFilter` builders for per-app split routing
//! - `TproxyFirewallPlan` builder & backend preference mapping
//! - Root `/dev/tun` (`TUNSETIFF` `IFF_TUN | IFF_NO_PI`) device + rtnetlink/mangle guard
//! - Android `settings global http_proxy` guard for `system_proxy` mode
//! - Crash-recovery & uninstall cleanup across TPROXY, TUN, and system proxy

use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs::Metadata;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6};
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Arc;

use anyhow::{bail, Result};
use async_trait::async_trait;
use ipnet::{Ipv4Net, Ipv6Net};
use meowz_common::{Network, ProcessInfo};
use meowz_listener::tproxy::{
    FirewallBackend, FirewallBackendPreference, L4Proto, SocketProtectFn, TproxyCapabilities,
    TproxyFirewall, TproxyFirewallPlan, UidFilter,
};
use meowz_tunnel::{ConnectionOwnerLookup, DirectBypassPredicate};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
#[cfg(not(target_os = "android"))]
use tracing::debug;
#[cfg(target_os = "android")]
use tracing::info;
use tracing::warn;

use crate::config_patch::{EffectiveRuntimeFlags, TunAddressPlan};
use crate::protocol::{KsuCapabilitiesDto, KsuPerAppDto, KsuProxyMode, KsuSettingsDto};
use crate::storage::{ensure_private_dir, read_text_nofollow, write_text_atomic, DaemonConfig};

const PACKAGES_LIST_PATH: &str = "/data/system/packages.list";
const TUN_DEV_NAME: &str = "mz0";
const TUN_MTU: u16 = 1500;
const NETD_FWMARK_MASK: u32 = 0x000f_ffff;

/// Set high-bit `SO_MARK` bits while preserving Android `netd`'s low 20-bit fwmark.
pub fn apply_mark_preserving_low_bits(fd: RawFd, value: u32, mask: u32) -> io::Result<()> {
    let mut current: libc::c_int = 0;
    let mut len: libc::socklen_t = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
    // SAFETY: `fd` is an open socket descriptor and `current` is writable for `len` bytes.
    let rc = unsafe {
        libc::getsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_MARK,
            std::ptr::addr_of_mut!(current).cast(),
            &mut len,
        )
    };
    let old = if rc == 0 { current as u32 } else { 0 };
    let next = compute_preserved_mark(old, value, mask);
    let next_c: libc::c_int = next as libc::c_int;
    // SAFETY: `fd` is an open socket descriptor and `next_c` lives through the syscall.
    let rc = unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_MARK,
            std::ptr::addr_of!(next_c).cast(),
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

pub const fn compute_preserved_mark(old: u32, value: u32, mask: u32) -> u32 {
    (old & !mask) | (value & mask)
}

#[derive(Clone, Copy)]
pub struct AndroidMarkProtector {
    pub bypass_mark: u32,
}

impl AndroidMarkProtector {
    pub fn as_protect_fn(self) -> SocketProtectFn {
        let mark = self.bypass_mark;
        Arc::new(move |fd: RawFd| apply_mark_preserving_low_bits(fd, mark, mark))
    }
}

#[cfg(target_os = "android")]
impl meowz_common::SocketProtector for AndroidMarkProtector {
    fn protect(&self, fd: RawFd) -> io::Result<()> {
        debug_assert_eq!(self.bypass_mark & NETD_FWMARK_MASK, 0);
        apply_mark_preserving_low_bits(fd, self.bypass_mark, self.bypass_mark)
    }
}

#[cfg(not(target_os = "android"))]
impl AndroidMarkProtector {
    pub fn assert_disjoint_from_netd(self) {
        let _ = NETD_FWMARK_MASK;
        debug_assert_eq!(self.bypass_mark & NETD_FWMARK_MASK, 0);
    }
}

// -----------------------------------------------------------------------------
// /data/system/packages.list cache
// -----------------------------------------------------------------------------

#[derive(Default)]
struct PackagesSnapshot {
    stamp: Option<(u64, u64, i64, i64)>,
    pkg_to_uid: HashMap<String, u32>,
    uid_to_pkg: HashMap<u32, String>,
}

#[derive(Clone)]
pub struct PackageUidCache {
    path: std::path::PathBuf,
    inner: Arc<Mutex<PackagesSnapshot>>,
}

impl PackageUidCache {
    pub fn android_default() -> Self {
        Self::new(PACKAGES_LIST_PATH)
    }

    pub fn new(path: impl Into<std::path::PathBuf>) -> Self {
        Self {
            path: path.into(),
            inner: Arc::new(Mutex::new(PackagesSnapshot::default())),
        }
    }

    // Never reuse a snapshot after a failed read, including within the same
    // second. PackageManager replaces packages.list on install/uninstall.
    fn refresh_if_needed(&self, snap: &mut PackagesSnapshot, force: bool) -> Result<()> {
        let stamp = file_stamp(&std::fs::symlink_metadata(&self.path)?);
        if !force && snap.stamp == Some(stamp) {
            return Ok(());
        }
        let contents = read_text_nofollow(&self.path)?;
        if stamp != file_stamp(&std::fs::symlink_metadata(&self.path)?) {
            bail!("packages.list changed during resolution");
        }
        let (pkg_to_uid, uid_to_pkg) = parse_packages_list(&contents)?;
        *snap = PackagesSnapshot {
            stamp: Some(stamp),
            pkg_to_uid,
            uid_to_pkg,
        };
        Ok(())
    }

    pub fn uid_for_package(&self, package: &str) -> Option<u32> {
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap, false).ok()?;
        snap.pkg_to_uid.get(package).map(|uid| uid % 100_000)
    }

    pub fn package_for_uid(&self, uid: u32) -> Option<String> {
        let app_id = uid % 100_000;
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap, false).ok()?;
        snap.uid_to_pkg.get(&app_id).cloned()
    }

    // Android packages.list normally stores the user-0 uid. Expand only
    // exclusions to known secondary users. Never opt a second user into
    // capture just because that user has the same appId.
    fn excluded_uids(&self, uids: &HashSet<u32>) -> Result<HashSet<u32>> {
        let mut result = uids.clone();
        let users = self.path.with_file_name("users");
        let entries = match std::fs::read_dir(users) {
            Err(err)
                if err.kind() == io::ErrorKind::NotFound
                    && self.path != Path::new(PACKAGES_LIST_PATH) =>
            {
                return Ok(result)
            }
            other => other?,
        };
        for entry in entries {
            let entry = entry?;
            if !entry.file_type()?.is_dir() {
                continue;
            }
            let Some(user) = entry
                .file_name()
                .to_str()
                .and_then(|n| n.parse::<u32>().ok())
            else {
                continue;
            };
            for uid in uids {
                let full = user
                    .checked_mul(100_000)
                    .and_then(|v| v.checked_add(uid % 100_000))
                    .ok_or_else(|| anyhow::anyhow!("Invalid Android user ID"))?;
                result.insert(full);
            }
        }
        Ok(result)
    }

    pub fn resolve_packages(&self, packages: &[String]) -> Result<HashSet<u32>> {
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap, true)?;
        packages
            .iter()
            .map(|pkg| {
                snap.pkg_to_uid
                    .get(pkg)
                    .copied()
                    .ok_or_else(|| anyhow::anyhow!("Package not installed: {pkg}"))
            })
            .collect()
    }
}

fn file_stamp(meta: &Metadata) -> (u64, u64, i64, i64) {
    (meta.ino(), meta.len(), meta.mtime(), meta.mtime_nsec())
}

fn parse_packages_list(contents: &str) -> Result<(HashMap<String, u32>, HashMap<u32, String>)> {
    let mut pkg_to_uid = HashMap::new();
    let mut uid_to_pkg = HashMap::new();
    for line in contents.lines() {
        if line.trim().is_empty() {
            continue;
        }
        let mut parts = line.split_whitespace();
        let (Some(pkg), Some(uid_str)) = (parts.next(), parts.next()) else {
            bail!("Malformed packages.list row");
        };
        let uid = uid_str.parse::<u32>()?;
        let app_id = uid % 100_000;
        if pkg_to_uid
            .insert(pkg.to_owned(), uid)
            .is_some_and(|old| old != uid)
        {
            bail!("Ambiguous package UID in packages.list");
        }
        uid_to_pkg.entry(app_id).or_insert_with(|| pkg.to_owned());
    }
    Ok((pkg_to_uid, uid_to_pkg))
}

// -----------------------------------------------------------------------------
// Socket owner lookup (NETLINK_SOCK_DIAG with /proc/net fallback)
// -----------------------------------------------------------------------------

pub struct AndroidOwnerLookup {
    packages: Arc<PackageUidCache>,
}

impl AndroidOwnerLookup {
    pub fn new(packages: Arc<PackageUidCache>) -> Self {
        Self { packages }
    }
}

#[async_trait]
impl ConnectionOwnerLookup for AndroidOwnerLookup {
    async fn lookup(
        &self,
        network: Network,
        source: SocketAddr,
        destination: SocketAddr,
    ) -> Option<ProcessInfo> {
        let src = SocketAddr::new(source.ip().to_canonical(), source.port());
        let dst = SocketAddr::new(destination.ip().to_canonical(), destination.port());
        let uid = lookup_socket_uid_sock_diag(network, src, dst)
            .or_else(|| lookup_socket_uid_proc_net(network, src))?;
        let pkg = self.packages.package_for_uid(uid).unwrap_or_default();
        Some(ProcessInfo {
            name: pkg.clone(),
            path: pkg,
            uid: Some(uid),
        })
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn lookup_socket_uid_sock_diag(network: Network, src: SocketAddr, dst: SocketAddr) -> Option<u32> {
    const NETLINK_SOCK_DIAG: i32 = 4;
    const SOCK_DIAG_BY_FAMILY: u16 = 20;
    const NLM_F_REQUEST: u16 = 1;
    const NLMSG_ERROR: u16 = 2;
    const NLMSG_DONE: u16 = 3;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct InetDiagSockId {
        sport: [u8; 2],
        dport: [u8; 2],
        src: [u32; 4],
        dst: [u32; 4],
        ifindex: u32,
        cookie: [u32; 2],
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct InetDiagReqV2 {
        family: u8,
        protocol: u8,
        ext: u8,
        pad: u8,
        states: u32,
        id: InetDiagSockId,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct NlMsgHdr {
        len: u32,
        msg_type: u16,
        flags: u16,
        seq: u32,
        pid: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct ReqPacket {
        hdr: NlMsgHdr,
        req: InetDiagReqV2,
    }

    let (family, src_words, dst_words) = match (src.ip(), dst.ip()) {
        (IpAddr::V4(s), IpAddr::V4(d)) => (
            libc::AF_INET as u8,
            [u32::from_ne_bytes(s.octets()), 0, 0, 0],
            [u32::from_ne_bytes(d.octets()), 0, 0, 0],
        ),
        (IpAddr::V6(s), IpAddr::V6(d)) => {
            let so = s.octets();
            let do_ = d.octets();
            (
                libc::AF_INET6 as u8,
                [
                    u32::from_ne_bytes([so[0], so[1], so[2], so[3]]),
                    u32::from_ne_bytes([so[4], so[5], so[6], so[7]]),
                    u32::from_ne_bytes([so[8], so[9], so[10], so[11]]),
                    u32::from_ne_bytes([so[12], so[13], so[14], so[15]]),
                ],
                [
                    u32::from_ne_bytes([do_[0], do_[1], do_[2], do_[3]]),
                    u32::from_ne_bytes([do_[4], do_[5], do_[6], do_[7]]),
                    u32::from_ne_bytes([do_[8], do_[9], do_[10], do_[11]]),
                    u32::from_ne_bytes([do_[12], do_[13], do_[14], do_[15]]),
                ],
            )
        }
        _ => return None,
    };

    let protocol = match network {
        Network::Tcp => libc::IPPROTO_TCP as u8,
        Network::Udp => libc::IPPROTO_UDP as u8,
    };

    // SAFETY: creates a raw NETLINK_SOCK_DIAG socket closed before return.
    let fd = unsafe {
        libc::socket(
            libc::AF_NETLINK,
            libc::SOCK_DGRAM | libc::SOCK_CLOEXEC,
            NETLINK_SOCK_DIAG,
        )
    };
    if fd < 0 {
        return None;
    }
    struct FdGuard(RawFd);
    impl Drop for FdGuard {
        fn drop(&mut self) {
            // SAFETY: owns `self.0`.
            unsafe {
                libc::close(self.0);
            }
        }
    }
    let _guard = FdGuard(fd);

    let tv = libc::timeval {
        tv_sec: 0,
        tv_usec: 100_000,
    };
    // SAFETY: valid socket fd and initialized `timeval`.
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_RCVTIMEO,
            std::ptr::addr_of!(tv).cast(),
            std::mem::size_of::<libc::timeval>() as libc::socklen_t,
        );
    }

    let pkt = ReqPacket {
        hdr: NlMsgHdr {
            len: std::mem::size_of::<ReqPacket>() as u32,
            msg_type: SOCK_DIAG_BY_FAMILY,
            flags: NLM_F_REQUEST,
            seq: 1,
            pid: 0,
        },
        req: InetDiagReqV2 {
            family,
            protocol,
            ext: 0,
            pad: 0,
            states: u32::MAX,
            id: InetDiagSockId {
                sport: src.port().to_be_bytes(),
                dport: dst.port().to_be_bytes(),
                src: src_words,
                dst: dst_words,
                ifindex: 0,
                cookie: [u32::MAX, u32::MAX],
            },
        },
    };
    // SAFETY: `pkt` is `#[repr(C)]` POD of exact size `pkt.hdr.len`.
    let sent = unsafe {
        libc::send(
            fd,
            std::ptr::addr_of!(pkt).cast(),
            std::mem::size_of::<ReqPacket>(),
            0,
        )
    };
    if sent < 0 {
        return None;
    }

    let mut buf = [0u8; 4096];
    // SAFETY: `buf` is writable for `buf.len()` bytes.
    let n = unsafe { libc::recv(fd, buf.as_mut_ptr().cast(), buf.len(), 0) };
    if n < 16 {
        return None;
    }
    let slice = &buf[..n as usize];
    let msg_len = u32::from_ne_bytes(slice[0..4].try_into().ok()?) as usize;
    let msg_type = u16::from_ne_bytes(slice[4..6].try_into().ok()?);
    if msg_type == NLMSG_ERROR || msg_type == NLMSG_DONE || msg_type != SOCK_DIAG_BY_FAMILY {
        return None;
    }
    // `struct inet_diag_msg` is 72 bytes after the 16-byte nlmsghdr; `idiag_uid` is at offset 64.
    const UID_OFFSET: usize = 16 + 64;
    if msg_len < UID_OFFSET + 4 || slice.len() < UID_OFFSET + 4 {
        return None;
    }
    Some(u32::from_ne_bytes(
        slice[UID_OFFSET..UID_OFFSET + 4].try_into().ok()?,
    ))
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn lookup_socket_uid_sock_diag(
    _network: Network,
    _src: SocketAddr,
    _dst: SocketAddr,
) -> Option<u32> {
    None
}

fn lookup_socket_uid_proc_net(network: Network, src: SocketAddr) -> Option<u32> {
    let paths: &[&str] = match (network, src.ip()) {
        (Network::Tcp, IpAddr::V4(_)) => &["/proc/net/tcp", "/proc/net/tcp6"],
        (Network::Tcp, IpAddr::V6(_)) => &["/proc/net/tcp6"],
        (Network::Udp, IpAddr::V4(_)) => &["/proc/net/udp", "/proc/net/udp6"],
        (Network::Udp, IpAddr::V6(_)) => &["/proc/net/udp6"],
    };
    let target_port = src.port();
    for path in paths {
        let Ok(text) = std::fs::read_to_string(path) else {
            continue;
        };
        for line in text.lines().skip(1) {
            let fields: Vec<&str> = line.split_whitespace().collect();
            if fields.len() < 8 {
                continue;
            }
            let Some((ip_hex, port_hex)) = fields[1].split_once(':') else {
                continue;
            };
            let Ok(port) = u16::from_str_radix(port_hex, 16) else {
                continue;
            };
            if port != target_port {
                continue;
            }
            let Some(ip) = parse_proc_ip(ip_hex) else {
                continue;
            };
            if ip.to_canonical() == src.ip().to_canonical() {
                if let Ok(uid) = fields[7].parse::<u32>() {
                    return Some(uid);
                }
            }
        }
    }
    None
}

fn parse_proc_ip(hex: &str) -> Option<IpAddr> {
    if hex.len() == 8 {
        let word = u32::from_str_radix(hex, 16).ok()?;
        Some(IpAddr::V4(Ipv4Addr::from(word.to_ne_bytes())))
    } else if hex.len() == 32 {
        let mut bytes = [0u8; 16];
        for i in 0..4 {
            let chunk = &hex[i * 8..(i + 1) * 8];
            let word = u32::from_str_radix(chunk, 16).ok()?;
            bytes[i * 4..(i + 1) * 4].copy_from_slice(&word.to_ne_bytes());
        }
        Some(IpAddr::V6(Ipv6Addr::from(bytes)))
    } else {
        None
    }
}

// -----------------------------------------------------------------------------
// Per-app policy (UidFilter + DirectBypassPredicate)
// -----------------------------------------------------------------------------

pub fn build_per_app_policy(
    per_app: &KsuPerAppDto,
    packages: &PackageUidCache,
) -> Result<(UidFilter, Option<DirectBypassPredicate>)> {
    if !["proxy", "bypass"]
        .iter()
        .any(|mode| per_app.mode.eq_ignore_ascii_case(mode))
    {
        bail!("Invalid per-app mode");
    }
    if per_app.packages.is_empty() {
        return Ok((UidFilter::All, None));
    }
    let resolved_uids: Arc<HashSet<u32>> = Arc::new(packages.resolve_packages(&per_app.packages)?);
    let pkg_set: Arc<HashSet<String>> = Arc::new(per_app.packages.iter().cloned().collect());
    let bypass = per_app.mode.eq_ignore_ascii_case("bypass");
    let mut sorted: Vec<u32> = if bypass {
        packages
            .excluded_uids(&resolved_uids)?
            .into_iter()
            .collect()
    } else {
        resolved_uids.iter().copied().collect()
    };
    sorted.sort_unstable();
    let ranges: Vec<(u32, u32)> = sorted.into_iter().map(|u| (u, u)).collect();

    if bypass {
        let app_ids: HashSet<u32> = resolved_uids.iter().map(|uid| uid % 100_000).collect();
        let predicate: DirectBypassPredicate = Arc::new(move |meta| {
            meta.uid
                .is_some_and(|uid| app_ids.contains(&(uid % 100_000)))
                || (!meta.process.is_empty() && pkg_set.contains(meta.process.as_str()))
        });
        Ok((UidFilter::Exclude(ranges), Some(predicate)))
    } else {
        let cache = packages.clone();
        let predicate: DirectBypassPredicate = Arc::new(move |meta| {
            let Some(uid) = meta.uid else {
                return true;
            };
            if !resolved_uids.contains(&uid) {
                return true;
            }
            // Revalidate positive matches before using the installed UID.
            // This also covers UID recycling before the next lifecycle tick.
            let mut snap = cache.inner.lock();
            cache.refresh_if_needed(&mut snap, false).is_err()
                || !pkg_set
                    .iter()
                    .any(|pkg| snap.pkg_to_uid.get(pkg) == Some(&uid))
        });
        Ok((UidFilter::Allow(ranges), Some(predicate)))
    }
}

// -----------------------------------------------------------------------------
// Capabilities & TproxyFirewallPlan
// -----------------------------------------------------------------------------

pub fn firewall_pref_from_str(s: &str) -> FirewallBackendPreference {
    match s {
        "nft_first" => FirewallBackendPreference::AutoNftFirst,
        "iptables_first" => FirewallBackendPreference::AutoIptablesFirst,
        "iptables" => FirewallBackendPreference::IptablesOnly,
        "nftables" => FirewallBackendPreference::NftablesOnly,
        _ => FirewallBackendPreference::AutoNftFirst,
    }
}

pub fn backend_name(backend: FirewallBackend) -> &'static str {
    match backend {
        FirewallBackend::Nftables => "nftables",
        FirewallBackend::Iptables => "iptables",
    }
}

pub fn probe_tun_supported() -> bool {
    Path::new("/dev/tun").exists() || Path::new("/dev/net/tun").exists()
}

pub fn probe_capabilities(cfg: &DaemonConfig) -> (TproxyCapabilities, KsuCapabilitiesDto) {
    let pref = firewall_pref_from_str(&cfg.firewall_backend);
    let caps = TproxyFirewall::probe(pref);
    let tun_supported = probe_tun_supported();
    let dto = KsuCapabilitiesDto {
        tproxy_v4: caps.v4.is_some(),
        tproxy_v6: caps.v6.is_some(),
        firewall_v4_backend: caps.v4.map(|b| backend_name(b).to_owned()),
        firewall_v6_backend: caps.v6.map(|b| backend_name(b).to_owned()),
        tun_supported,
        diagnostics: caps.diagnostics.clone(),
    };
    (caps, dto)
}

pub fn default_bypass_cidrs_v4() -> Vec<Ipv4Net> {
    [
        "0.0.0.0/8",
        "10.0.0.0/8",
        "100.64.0.0/10",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "224.0.0.0/4",
        "240.0.0.0/4",
        "255.255.255.255/32",
    ]
    .into_iter()
    .map(|s| s.parse().expect("valid static v4 CIDR"))
    .collect()
}

pub fn default_bypass_cidrs_v6() -> Vec<Ipv6Net> {
    ["::1/128", "fc00::/7", "fe80::/10", "ff00::/8"]
        .into_iter()
        .map(|s| s.parse().expect("valid static v6 CIDR"))
        .collect()
}

// -----------------------------------------------------------------------------
// Pre-flight port conflict detection (never kill foreign processes)
// -----------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct PortConflictError {
    pub port: u16,
    pub proto: &'static str,
    pub role: &'static str,
    pub bind_addr: SocketAddr,
}

impl std::fmt::Display for PortConflictError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "Port {} ({} {} on {}) is already in use by another process; stop standard MeowZ VPN or change port in settings",
            self.port, self.role, self.proto, self.bind_addr
        )
    }
}

impl std::error::Error for PortConflictError {}

pub fn mixed_bind_addr(settings: &KsuSettingsDto) -> SocketAddr {
    let bind_ip = if settings.allow_lan {
        IpAddr::V4(Ipv4Addr::UNSPECIFIED)
    } else {
        IpAddr::V4(Ipv4Addr::LOCALHOST)
    };
    SocketAddr::new(bind_ip, settings.mixed_port)
}

fn check_tcp_bind_available(addr: SocketAddr, role: &'static str) -> Result<()> {
    match std::net::TcpListener::bind(addr) {
        Ok(listener) => {
            drop(listener);
            Ok(())
        }
        Err(err) if err.kind() == io::ErrorKind::AddrInUse => Err(PortConflictError {
            port: addr.port(),
            proto: "TCP",
            role,
            bind_addr: addr,
        }
        .into()),
        Err(err) => Err(err.into()),
    }
}

fn check_udp_bind_available(addr: SocketAddr, role: &'static str) -> Result<()> {
    match std::net::UdpSocket::bind(addr) {
        Ok(sock) => {
            drop(sock);
            Ok(())
        }
        Err(err) if err.kind() == io::ErrorKind::AddrInUse => Err(PortConflictError {
            port: addr.port(),
            proto: "UDP",
            role,
            bind_addr: addr,
        }
        .into()),
        Err(err) => Err(err.into()),
    }
}

/// Probe every listener port required by the active mode before touching
/// process globals, firewall chains, routing tables, or Android settings.
pub fn preflight_check_ports(settings: &KsuSettingsDto, use_v6: bool) -> Result<()> {
    match settings.mode {
        KsuProxyMode::SystemProxy => {
            if settings.mixed_port == 0 {
                bail!("mixed_port must be non-zero in system_proxy mode");
            }
            check_tcp_bind_available(mixed_bind_addr(settings), "mixed")?;
        }
        KsuProxyMode::Tproxy => {
            if settings.tproxy_port == 0 {
                bail!("tproxy_port must be non-zero in tproxy mode");
            }
            if settings.mixed_port > 0 && settings.mixed_port == settings.tproxy_port {
                bail!(
                    "mixed_port and tproxy_port cannot both be {}",
                    settings.tproxy_port
                );
            }
            if settings.mixed_port > 0 {
                check_tcp_bind_available(mixed_bind_addr(settings), "mixed")?;
            }
            let addr_v4 = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), settings.tproxy_port);
            check_tcp_bind_available(addr_v4, "tproxy")?;
            check_udp_bind_available(addr_v4, "tproxy")?;
            if use_v6 {
                let addr_v6 =
                    SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), settings.tproxy_port);
                if let Err(err) = check_tcp_bind_available(addr_v6, "tproxy") {
                    if err.downcast_ref::<PortConflictError>().is_some() {
                        return Err(err);
                    }
                    warn!("IPv6 TPROXY TCP probe skipped on {addr_v6}: {err:#}");
                }
                if let Err(err) = check_udp_bind_available(addr_v6, "tproxy") {
                    if err.downcast_ref::<PortConflictError>().is_some() {
                        return Err(err);
                    }
                    warn!("IPv6 TPROXY UDP probe skipped on {addr_v6}: {err:#}");
                }
            }
        }
        KsuProxyMode::Tun => {
            if settings.mixed_port > 0 {
                check_tcp_bind_available(mixed_bind_addr(settings), "mixed")?;
            }
        }
    }
    Ok(())
}

// -----------------------------------------------------------------------------
// Dynamic non-uplink interface & foreign subnet discovery (RT / ZeroTier / LXC)
// -----------------------------------------------------------------------------

const OVERLAY_IFACE_PREFIXES: &[&str] = &[
    "rt",
    "zt",
    "lxc",
    "veth",
    "docker",
    "virbr",
    "tailscale",
    "wg",
    "rmnet_ims",
];

fn is_safe_iface_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 15
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_.:+-".contains(&b))
}

fn is_hardware_uplink_name(name: &str) -> bool {
    name.starts_with("wlan")
        || name.starts_with("rmnet_data")
        || name.starts_with("ccmni")
        || name.starts_with("eth")
}

/// Inspect a sysfs `/sys/class/net`-style directory to detect local bridges,
/// TUN/TAP overlays, veths, and VLANs regardless of interface naming (e.g.
/// `ztre4rytxk`, `lxcbr0`, `rt0`).
pub fn discover_local_bypass_ifaces(
    sys_net_dir: &Path,
    exclude_iface: Option<&str>,
) -> Vec<String> {
    let Ok(entries) = std::fs::read_dir(sys_net_dir) else {
        return Vec::new();
    };
    let mut discovered = BTreeSet::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name == "lo" || exclude_iface == Some(name.as_str()) {
            continue;
        }
        if !is_safe_iface_name(&name) || is_hardware_uplink_name(&name) {
            continue;
        }
        let path = entry.path();
        let is_bridge = path.join("bridge").is_dir();
        let is_tun_tap = path.join("tun_flags").exists();
        let is_virtual_uevent = std::fs::read_to_string(path.join("uevent"))
            .ok()
            .is_some_and(|txt| {
                txt.lines().any(|line| {
                    matches!(
                        line.trim(),
                        "DEVTYPE=bridge" | "DEVTYPE=veth" | "DEVTYPE=vlan"
                    )
                })
            });
        let matches_prefix = OVERLAY_IFACE_PREFIXES
            .iter()
            .any(|prefix| name.starts_with(prefix));
        if is_bridge || is_tun_tap || is_virtual_uevent || matches_prefix {
            discovered.insert(name);
        }
    }
    discovered.into_iter().collect()
}

pub fn effective_bypass_ifaces(
    configured: &[String],
    sys_net_dir: &Path,
    exclude_iface: Option<&str>,
) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for raw in configured
        .iter()
        .cloned()
        .chain(discover_local_bypass_ifaces(sys_net_dir, exclude_iface))
    {
        if raw == "lo" || exclude_iface == Some(raw.as_str()) {
            continue;
        }
        if seen.insert(raw.clone()) {
            out.push(raw);
        }
    }
    out
}

fn overlaps_v4(a: Ipv4Net, b: Ipv4Net) -> bool {
    a.contains(&b.network()) || b.contains(&a.network())
}

fn overlaps_v6(a: Ipv6Net, b: Ipv6Net) -> bool {
    a.contains(&b.network()) || b.contains(&a.network())
}

fn merge_cidrs_v4(
    base: Vec<Ipv4Net>,
    extra: &[Ipv4Net],
    fake_ip_v4: Option<Ipv4Net>,
) -> Vec<Ipv4Net> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for cidr in base.into_iter().chain(extra.iter().copied()) {
        let normalized = cidr.trunc();
        if fake_ip_v4.is_some_and(|fake| overlaps_v4(normalized, fake)) {
            continue;
        }
        if seen.insert(normalized) {
            out.push(normalized);
        }
    }
    out
}

fn merge_cidrs_v6(
    base: Vec<Ipv6Net>,
    extra: &[Ipv6Net],
    fake_ip_v6: Option<Ipv6Net>,
) -> Vec<Ipv6Net> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for cidr in base.into_iter().chain(extra.iter().copied()) {
        let normalized = cidr.trunc();
        if fake_ip_v6.is_some_and(|fake| overlaps_v6(normalized, fake)) {
            continue;
        }
        if seen.insert(normalized) {
            out.push(normalized);
        }
    }
    out
}

fn iface_matches_pattern(pattern: &str, name: &str) -> bool {
    if let Some(prefix) = pattern
        .strip_suffix('*')
        .or_else(|| pattern.strip_suffix('+'))
    {
        name.starts_with(prefix)
    } else {
        name == pattern
    }
}

pub fn should_include_route_in_bypass(
    table: u32,
    oif: Option<u32>,
    bypass_indices: &HashSet<u32>,
    exclude_table: u32,
) -> bool {
    if oif.is_some_and(|idx| bypass_indices.contains(&idx)) {
        return true;
    }
    // Only include oif-less routes from non-system, non-netd custom tables (< 1000,
    // e.g. RustTier table 250); never pull Android netd per-uplink tables (>= 1000)
    // or routes explicitly bound to non-bypass uplinks like wlan0 / rmnet_data0.
    oif.is_none()
        && table != 0
        && table < 1000
        && table != 253
        && table != 254
        && table != 255
        && table != exclude_table
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn discover_dynamic_bypass_cidrs(
    bypass_ifaces: &[String],
    exclude_table: u32,
    fake_ip_v4: Option<Ipv4Net>,
    fake_ip_v6: Option<Ipv6Net>,
) -> (Vec<Ipv4Net>, Vec<Ipv6Net>) {
    let mut bypass_indices = HashSet::new();
    if let Ok(entries) = std::fs::read_dir("/sys/class/net") {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name == "lo" {
                continue;
            }
            if bypass_ifaces
                .iter()
                .any(|pat| iface_matches_pattern(pat, &name))
            {
                if let Ok(cname) = std::ffi::CString::new(name) {
                    // SAFETY: `cname` is NUL-terminated.
                    let idx = unsafe { libc::if_nametoindex(cname.as_ptr()) };
                    if idx != 0 {
                        bypass_indices.insert(idx);
                    }
                }
            }
        }
    }

    let Ok((mut v4, mut v6)) = tun_routing::dump_bypass_cidrs(&bypass_indices, exclude_table)
    else {
        return (Vec::new(), Vec::new());
    };
    v4.retain(|c| !fake_ip_v4.is_some_and(|fake| overlaps_v4(*c, fake)));
    v6.retain(|c| !fake_ip_v6.is_some_and(|fake| overlaps_v6(*c, fake)));
    (v4, v6)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn discover_dynamic_bypass_cidrs(
    _bypass_ifaces: &[String],
    _exclude_table: u32,
    _fake_ip_v4: Option<Ipv4Net>,
    _fake_ip_v6: Option<Ipv6Net>,
) -> (Vec<Ipv4Net>, Vec<Ipv6Net>) {
    (Vec::new(), Vec::new())
}

#[allow(clippy::too_many_arguments)]
pub fn build_tproxy_firewall_plan_with_bypass(
    cfg: &DaemonConfig,
    tproxy_port: u16,
    use_v6: bool,
    flags: &EffectiveRuntimeFlags,
    uid_filter: UidFilter,
    bypass_ifaces: Vec<String>,
    extra_cidrs_v4: &[Ipv4Net],
    extra_cidrs_v6: &[Ipv6Net],
) -> TproxyFirewallPlan {
    // Both upstream backends process DNS, DoT and fake-IP shortcuts before
    // their UID filter. With a restricted policy, let the normal filtered
    // path handle those destinations instead of capturing exempt apps.
    let unrestricted = matches!(uid_filter, UidFilter::All);
    let block_ports = if unrestricted && flags.dns_hijacking {
        vec![(L4Proto::Tcp, 853)]
    } else {
        Vec::new()
    };
    TproxyFirewallPlan {
        v4_listen: Some(SocketAddrV4::new(Ipv4Addr::LOCALHOST, tproxy_port)),
        v6_listen: use_v6.then(|| SocketAddrV6::new(Ipv6Addr::LOCALHOST, tproxy_port, 0, 0)),
        bypass_mark: (cfg.bypass_mark, cfg.bypass_mark),
        intercept_mark: (cfg.intercept_mark, cfg.intercept_mark),
        route_table: cfg.route_table,
        route_rule_priority: cfg.route_rule_priority,
        dns_hijack: unrestricted && flags.dns_hijacking,
        block_ports,
        fake_ip_v4: flags.fake_ip_v4.filter(|_| unrestricted),
        fake_ip_v6: flags.fake_ip_v6.filter(|_| unrestricted),
        bypass_ifaces,
        bypass_cidrs_v4: merge_cidrs_v4(
            default_bypass_cidrs_v4(),
            extra_cidrs_v4,
            flags.fake_ip_v4,
        ),
        bypass_cidrs_v6: merge_cidrs_v6(
            default_bypass_cidrs_v6(),
            extra_cidrs_v6,
            flags.fake_ip_v6,
        ),
        uid_filter,
        include_root: false,
        lan_ifaces: Vec::new(),
    }
}

pub fn build_tproxy_firewall_plan(
    cfg: &DaemonConfig,
    tproxy_port: u16,
    use_v6: bool,
    flags: &EffectiveRuntimeFlags,
    uid_filter: UidFilter,
) -> TproxyFirewallPlan {
    let bypass_ifaces =
        effective_bypass_ifaces(&cfg.bypass_ifaces, Path::new("/sys/class/net"), None);
    let (extra_v4, extra_v6) = discover_dynamic_bypass_cidrs(
        &bypass_ifaces,
        cfg.route_table,
        flags.fake_ip_v4,
        flags.fake_ip_v6,
    );
    build_tproxy_firewall_plan_with_bypass(
        cfg,
        tproxy_port,
        use_v6,
        flags,
        uid_filter,
        bypass_ifaces,
        &extra_v4,
        &extra_v6,
    )
}

/// Pure renderer for Kernel TUN `mangle OUTPUT` iptables-restore rules.
pub fn render_tun_iptables_script(
    v6: bool,
    cfg: &DaemonConfig,
    flags: &EffectiveRuntimeFlags,
    uid_filter: &UidFilter,
    bypass_ifaces: &[String],
    bypass_cidrs_v4: &[Ipv4Net],
    bypass_cidrs_v6: &[Ipv6Net],
) -> String {
    let chain = if v6 { "MZ_TUN_OUT6" } else { "MZ_TUN_OUT4" };
    let mut script = format!("*mangle\n:{chain} - [0:0]\n-F {chain}\n");
    let bmark = cfg.bypass_mark;
    let imark = cfg.intercept_mark;
    script.push_str(&format!(
        "-A {chain} -m mark --mark 0x{bmark:x}/0x{bmark:x} -j RETURN\n"
    ));
    script.push_str(&format!("-A {chain} -o {TUN_DEV_NAME} -j RETURN\n"));
    for iface in bypass_ifaces {
        if iface == "lo" {
            continue;
        }
        let normalized = iface.replace('*', "+");
        script.push_str(&format!("-A {chain} -o {normalized} -j RETURN\n"));
    }
    // Match the TPROXY plan: early shortcuts are global in scope.
    let unrestricted = matches!(uid_filter, UidFilter::All);
    if unrestricted {
        if let Some(fake_ip) = if v6 {
            flags.fake_ip_v6.map(|n| n.to_string())
        } else {
            flags.fake_ip_v4.map(|n| n.to_string())
        } {
            script.push_str(&format!(
                "-A {chain} -d {fake_ip} -j MARK --set-xmark 0x{imark:x}/0x{imark:x}\n"
            ));
            script.push_str(&format!("-A {chain} -d {fake_ip} -j RETURN\n"));
        }
        if flags.dns_hijacking {
            if v6 {
                script.push_str(&format!("-A {chain} -d fe80::/10 -j RETURN\n"));
                script.push_str(&format!("-A {chain} -d ff00::/8 -j RETURN\n"));
            } else {
                script.push_str(&format!("-A {chain} -d 224.0.0.0/4 -j RETURN\n"));
                script.push_str(&format!("-A {chain} -d 255.255.255.255/32 -j RETURN\n"));
            }
            for proto in ["udp", "tcp"] {
                script.push_str(&format!(
                "-A {chain} -p {proto} --dport 53 -j MARK --set-xmark 0x{imark:x}/0x{imark:x}\n"
            ));
                script.push_str(&format!("-A {chain} -p {proto} --dport 53 -j RETURN\n"));
            }
        }
    }
    // Clear intercept_mask on reflected loopback traffic before returning so
    // `fwmark_reflect=1` packets never linger with our mark on `lo`.
    script.push_str(&format!(
        "-A {chain} -o lo -m mark --mark 0x{imark:x}/0x{imark:x} -j MARK --set-xmark 0x0/0x{imark:x}\n"
    ));
    script.push_str(&format!("-A {chain} -o lo -j RETURN\n"));
    if v6 {
        for cidr in bypass_cidrs_v6 {
            script.push_str(&format!("-A {chain} -d {cidr} -j RETURN\n"));
        }
    } else {
        for cidr in bypass_cidrs_v4 {
            script.push_str(&format!("-A {chain} -d {cidr} -j RETURN\n"));
        }
    }
    if unrestricted && flags.dns_hijacking {
        script.push_str(&format!("-A {chain} -p tcp --dport 853 -j DROP\n"));
    }
    script.push_str(&format!("-A {chain} -m owner --uid-owner 0 -j RETURN\n"));
    match uid_filter {
        UidFilter::All => {
            script.push_str(&format!(
                "-A {chain} -j MARK --set-xmark 0x{imark:x}/0x{imark:x}\n"
            ));
        }
        UidFilter::Exclude(ranges) => {
            for &(start, end) in ranges {
                script.push_str(&format!(
                    "-A {chain} -m owner --uid-owner {start}:{end} -j RETURN\n"
                ));
            }
            script.push_str(&format!(
                "-A {chain} -j MARK --set-xmark 0x{imark:x}/0x{imark:x}\n"
            ));
        }
        UidFilter::Allow(ranges) => {
            for &(start, end) in ranges {
                script.push_str(&format!(
                    "-A {chain} -m owner --uid-owner {start}:{end} -j MARK --set-xmark 0x{imark:x}/0x{imark:x}\n"
                ));
            }
        }
    }
    script.push_str("COMMIT\n");
    script
}

// -----------------------------------------------------------------------------
// Root Kernel TUN device & rtnetlink/mangle guard
// -----------------------------------------------------------------------------

pub struct KernelTunDevice {
    fd: tokio::io::unix::AsyncFd<OwnedFd>,
    name: String,
}

impl KernelTunDevice {
    pub fn open() -> io::Result<Self> {
        use std::os::fd::FromRawFd;
        const IFF_TUN: libc::c_short = 0x0001;
        const IFF_NO_PI: libc::c_short = 0x1000;
        const IFF_TUN_EXCL: libc::c_short = 0x8000u16 as libc::c_short;
        const TUNSETIFF: libc::c_ulong = 0x4004_54ca;

        #[repr(C)]
        struct IfReq {
            ifr_name: [u8; libc::IFNAMSIZ],
            ifr_flags: libc::c_short,
            _pad: [u8; 22],
        }

        let dev_path = if Path::new("/dev/tun").exists() {
            c"/dev/tun"
        } else {
            c"/dev/net/tun"
        };
        // SAFETY: `dev_path` is a valid static C string literal.
        let raw_fd = unsafe {
            libc::open(
                dev_path.as_ptr(),
                libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if raw_fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `raw_fd` is newly opened and owned exclusively by `owned`.
        let owned = unsafe { OwnedFd::from_raw_fd(raw_fd) };

        let mut ifr = IfReq {
            ifr_name: [0u8; libc::IFNAMSIZ],
            ifr_flags: IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL,
            _pad: [0u8; 22],
        };
        let bytes = TUN_DEV_NAME.as_bytes();
        ifr.ifr_name[..bytes.len()].copy_from_slice(bytes);

        // SAFETY: `owned` is a valid TUN fd and `ifr` matches kernel `struct ifreq`.
        let rc = unsafe {
            libc::ioctl(
                owned.as_raw_fd(),
                TUNSETIFF as _,
                std::ptr::addr_of_mut!(ifr),
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        let name_end = ifr
            .ifr_name
            .iter()
            .position(|&b| b == 0)
            .unwrap_or(libc::IFNAMSIZ);
        let name = String::from_utf8_lossy(&ifr.ifr_name[..name_end]).into_owned();
        // SAFETY: `owned` is uniquely owned and stays open for the lifetime of `AsyncFd`.
        let fd = unsafe { tokio::io::unix::AsyncFd::register(owned) }?;
        Ok(Self { fd, name })
    }

    pub fn name(&self) -> &str {
        &self.name
    }

    pub fn mtu() -> u16 {
        TUN_MTU
    }
}

impl meowz_listener::tun::embedded::PacketDevice for KernelTunDevice {
    async fn recv(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let mut guard = self.fd.readable().await?;
            match guard.try_io(|inner| {
                let fd = inner.get_ref().as_raw_fd();
                // SAFETY: `buf` is valid writable memory of `buf.len()` bytes.
                let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
                if n < 0 {
                    Err(io::Error::last_os_error())
                } else {
                    Ok(n as usize)
                }
            }) {
                Ok(result) => return result,
                Err(_would_block) => continue,
            }
        }
    }

    async fn send(&self, packet: &[u8]) -> io::Result<()> {
        loop {
            let mut guard = self.fd.writable().await?;
            match guard.try_io(|inner| {
                let fd = inner.get_ref().as_raw_fd();
                // SAFETY: `packet` is valid readable memory of `packet.len()` bytes.
                let n = unsafe { libc::write(fd, packet.as_ptr().cast(), packet.len()) };
                if n < 0 {
                    Err(io::Error::last_os_error())
                } else {
                    Ok(())
                }
            }) {
                Ok(result) => return result,
                Err(_would_block) => continue,
            }
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn detect_default_uplink_iface(bypass_mark: u32) -> Option<String> {
    tun_routing::detect_default_uplink_iface(bypass_mark)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn detect_default_uplink_iface(_bypass_mark: u32) -> Option<String> {
    None
}

// -----------------------------------------------------------------------------
// Active network classification & local timezone detection
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ActiveNetworkKind {
    Wifi,
    Ethernet,
    Cellular,
    #[default]
    Other,
}

impl ActiveNetworkKind {
    pub fn ledger_label(self) -> &'static str {
        match self {
            Self::Wifi => "Wi-Fi",
            Self::Ethernet => "Ethernet",
            Self::Cellular => "Cellular",
            Self::Other => "Other",
        }
    }
}

pub fn classify_interface_name(name: &str, sys_net_dir: &Path) -> ActiveNetworkKind {
    let iface_dir = sys_net_dir.join(name);
    if iface_dir.join("wireless").exists() || iface_dir.join("phy80211").exists() {
        return ActiveNetworkKind::Wifi;
    }
    if let Ok(uevent) = std::fs::read_to_string(iface_dir.join("uevent")) {
        for line in uevent.lines() {
            match line.trim() {
                "DEVTYPE=wlan" => return ActiveNetworkKind::Wifi,
                "DEVTYPE=wwan" => return ActiveNetworkKind::Cellular,
                _ => {}
            }
        }
    }
    if ["wlan", "wifi", "wlp", "swlan", "p2p"]
        .iter()
        .any(|prefix| name.starts_with(prefix))
    {
        return ActiveNetworkKind::Wifi;
    }
    if ["rmnet", "ccmni", "wwan", "pdp", "clat"]
        .iter()
        .any(|prefix| name.starts_with(prefix))
    {
        return ActiveNetworkKind::Cellular;
    }
    if ["eth", "enp", "eno", "ens", "usb", "rndis", "ncm"]
        .iter()
        .any(|prefix| name.starts_with(prefix))
    {
        return ActiveNetworkKind::Ethernet;
    }
    ActiveNetworkKind::Other
}

fn scan_sysfs_active_network(sys_net_dir: &Path) -> ActiveNetworkKind {
    let Ok(entries) = std::fs::read_dir(sys_net_dir) else {
        return ActiveNetworkKind::Other;
    };
    let mut best = ActiveNetworkKind::Other;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name == "lo" || name == TUN_DEV_NAME {
            continue;
        }
        let operstate = std::fs::read_to_string(entry.path().join("operstate"))
            .ok()
            .map(|s| s.trim().to_ascii_lowercase());
        if operstate.as_deref() != Some("up") {
            continue;
        }
        let kind = classify_interface_name(&name, sys_net_dir);
        best = match (best, kind) {
            (ActiveNetworkKind::Wifi, _) | (_, ActiveNetworkKind::Wifi) => ActiveNetworkKind::Wifi,
            (ActiveNetworkKind::Ethernet, _) | (_, ActiveNetworkKind::Ethernet) => {
                ActiveNetworkKind::Ethernet
            }
            (ActiveNetworkKind::Cellular, _) | (_, ActiveNetworkKind::Cellular) => {
                ActiveNetworkKind::Cellular
            }
            _ => ActiveNetworkKind::Other,
        };
    }
    best
}

pub fn detect_active_network(bypass_mark: u32) -> ActiveNetworkKind {
    let sys_net = Path::new("/sys/class/net");
    if let Some(iface) = detect_default_uplink_iface(bypass_mark) {
        let kind = classify_interface_name(&iface, sys_net);
        if kind != ActiveNetworkKind::Other {
            return kind;
        }
    }
    scan_sysfs_active_network(sys_net)
}

#[cfg(unix)]
pub fn detect_local_time_zone() -> meowz_common::traffic_ledger::TimeZone {
    static TZ_LOCK: Mutex<()> = Mutex::new(());
    let _guard = TZ_LOCK.lock();

    fn gmtoff_at(unix: i64) -> i32 {
        let t = unix as libc::time_t;
        let mut tm: libc::tm = unsafe { std::mem::zeroed() };
        // SAFETY: `t` and `tm` are valid pointers; serialized under `TZ_LOCK`.
        let ptr = unsafe { libc::localtime_r(&t, &mut tm) };
        if ptr.is_null() {
            0
        } else {
            i32::try_from(tm.tm_gmtoff).unwrap_or(0)
        }
    }

    extern "C" {
        fn tzset();
    }
    // SAFETY: serialized under `TZ_LOCK` so `tzset()` + `localtime_r()` observe a coherent zone.
    unsafe {
        tzset();
    }
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| i64::try_from(d.as_secs()).unwrap_or(i64::MAX));
    let offset = gmtoff_at(now);
    let mut lo = now;
    for probe_secs in [86_400_i64, 2 * 86_400_i64] {
        let hi_probe = now.saturating_add(probe_secs);
        let probe_offset = gmtoff_at(hi_probe);
        if probe_offset != offset {
            let mut hi = hi_probe;
            while hi - lo > 1 {
                let mid = lo + (hi - lo) / 2;
                if gmtoff_at(mid) == offset {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            return meowz_common::traffic_ledger::TimeZone {
                offset,
                next: Some((hi, probe_offset)),
            };
        }
        lo = hi_probe;
    }
    meowz_common::traffic_ledger::TimeZone { offset, next: None }
}

#[cfg(not(unix))]
pub fn detect_local_time_zone() -> meowz_common::traffic_ledger::TimeZone {
    meowz_common::traffic_ledger::TimeZone::default()
}

pub fn local_date_for_unix(
    unix_secs: i64,
    tz: meowz_common::traffic_ledger::TimeZone,
) -> time::Date {
    const UNIX_EPOCH_JULIAN_DAY: i32 = 2_440_588;
    time::Date::from_julian_day(tz.day(unix_secs).saturating_add(UNIX_EPOCH_JULIAN_DAY))
        .unwrap_or(time::Date::MIN)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod tun_routing {
    use super::*;
    use netlink_packet_core::{
        NetlinkHeader, NetlinkMessage, NetlinkPayload, NLM_F_ACK, NLM_F_CREATE, NLM_F_DUMP,
        NLM_F_EXCL, NLM_F_REPLACE, NLM_F_REQUEST,
    };
    use netlink_packet_route::address::{AddressAttribute, AddressMessage};
    use netlink_packet_route::link::{LinkAttribute, LinkFlags, LinkMessage};
    use netlink_packet_route::route::{
        RouteAddress, RouteAttribute, RouteMessage, RouteProtocol, RouteScope, RouteType,
    };
    use netlink_packet_route::rule::{RuleAction, RuleAttribute, RuleMessage};
    use netlink_packet_route::{AddressFamily, RouteNetlinkMessage};
    use netlink_sys::{protocols::NETLINK_ROUTE, Socket, SocketAddr as NlSocketAddr};

    const TUN_CHAIN_V4: &str = "MZ_TUN_OUT4";
    const TUN_CHAIN_V6: &str = "MZ_TUN_OUT6";

    struct Netlink {
        socket: Socket,
        seq: u32,
    }

    impl Netlink {
        fn open() -> io::Result<Self> {
            let mut socket = Socket::new(NETLINK_ROUTE)?;
            socket.bind_auto()?;
            socket.connect(&NlSocketAddr::new(0, 0))?;
            Ok(Self { socket, seq: 0 })
        }

        fn dump(&mut self, payload: RouteNetlinkMessage) -> io::Result<Vec<RouteNetlinkMessage>> {
            self.seq = self.seq.wrapping_add(1);
            let mut header = NetlinkHeader::default();
            header.flags = NLM_F_REQUEST | NLM_F_DUMP;
            header.sequence_number = self.seq;
            let mut pkt = NetlinkMessage::new(header, NetlinkPayload::from(payload));
            pkt.finalize();
            let mut buf = vec![0u8; pkt.header.length as usize];
            pkt.serialize(&mut buf);
            self.socket.send(&buf, 0)?;

            let mut out = Vec::new();
            let mut recv_buf = vec![0u8; 64 * 1024];
            loop {
                let len = self.socket.recv(&mut &mut recv_buf[..], 0)?;
                let mut offset = 0;
                while offset < len {
                    let msg =
                        NetlinkMessage::<RouteNetlinkMessage>::deserialize(&recv_buf[offset..len])
                            .map_err(|e| io::Error::other(format!("netlink decode: {e}")))?;
                    let msg_len = msg.header.length as usize;
                    if msg_len < 16 || offset + msg_len > len {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "truncated netlink reply",
                        ));
                    }
                    offset += (msg_len + 3) & !3;
                    if msg.header.sequence_number != self.seq {
                        continue;
                    }
                    match msg.payload {
                        NetlinkPayload::Done(_) => return Ok(out),
                        NetlinkPayload::Error(e) => {
                            return match e.code {
                                None => Ok(out),
                                Some(_) => Err(e.to_io()),
                            };
                        }
                        NetlinkPayload::InnerMessage(inner) => out.push(inner),
                        _ => {}
                    }
                }
            }
        }

        fn request(&mut self, payload: RouteNetlinkMessage, flags: u16) -> io::Result<()> {
            self.seq = self.seq.wrapping_add(1);
            let mut header = NetlinkHeader::default();
            header.flags = NLM_F_REQUEST | flags;
            header.sequence_number = self.seq;
            let mut pkt = NetlinkMessage::new(header, NetlinkPayload::from(payload));
            pkt.finalize();
            let mut buf = vec![0u8; pkt.header.length as usize];
            pkt.serialize(&mut buf);
            self.socket.send(&buf, 0)?;

            let mut recv_buf = vec![0u8; 64 * 1024];
            loop {
                let len = self.socket.recv(&mut &mut recv_buf[..], 0)?;
                let mut offset = 0;
                while offset < len {
                    let msg =
                        NetlinkMessage::<RouteNetlinkMessage>::deserialize(&recv_buf[offset..len])
                            .map_err(|e| io::Error::other(format!("netlink decode: {e}")))?;
                    let msg_len = msg.header.length as usize;
                    if msg_len < 16 || offset + msg_len > len {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "truncated netlink reply",
                        ));
                    }
                    offset += (msg_len + 3) & !3;
                    if msg.header.sequence_number != self.seq {
                        continue;
                    }
                    match msg.payload {
                        NetlinkPayload::Done(_) => return Ok(()),
                        NetlinkPayload::Error(e) => {
                            return match e.code {
                                None => Ok(()),
                                Some(_) => Err(e.to_io()),
                            };
                        }
                        _ => {}
                    }
                }
            }
        }

        fn get_route_oif(&mut self, dst: IpAddr, mark: u32) -> io::Result<Option<u32>> {
            self.seq = self.seq.wrapping_add(1);
            let mut msg = RouteMessage::default();
            match dst {
                IpAddr::V4(ip4) => {
                    msg.header.address_family = AddressFamily::Inet;
                    msg.header.destination_prefix_length = 32;
                    msg.attributes
                        .push(RouteAttribute::Destination(RouteAddress::Inet(ip4)));
                }
                IpAddr::V6(ip6) => {
                    msg.header.address_family = AddressFamily::Inet6;
                    msg.header.destination_prefix_length = 128;
                    msg.attributes
                        .push(RouteAttribute::Destination(RouteAddress::Inet6(ip6)));
                }
            }
            if mark != 0 {
                msg.attributes.push(RouteAttribute::Mark(mark));
            }
            let mut header = NetlinkHeader::default();
            header.flags = NLM_F_REQUEST;
            header.sequence_number = self.seq;
            let mut pkt = NetlinkMessage::new(
                header,
                NetlinkPayload::from(RouteNetlinkMessage::GetRoute(msg)),
            );
            pkt.finalize();
            let mut buf = vec![0u8; pkt.header.length as usize];
            pkt.serialize(&mut buf);
            self.socket.send(&buf, 0)?;

            let mut recv_buf = vec![0u8; 16 * 1024];
            let mut oif = None;
            loop {
                let len = self.socket.recv(&mut &mut recv_buf[..], 0)?;
                let mut offset = 0;
                while offset < len {
                    let msg =
                        NetlinkMessage::<RouteNetlinkMessage>::deserialize(&recv_buf[offset..len])
                            .map_err(|e| io::Error::other(format!("netlink decode: {e}")))?;
                    let msg_len = msg.header.length as usize;
                    if msg_len < 16 || offset + msg_len > len {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "truncated netlink reply",
                        ));
                    }
                    offset += (msg_len + 3) & !3;
                    if msg.header.sequence_number != self.seq {
                        continue;
                    }
                    match msg.payload {
                        NetlinkPayload::Done(_) => return Ok(oif),
                        NetlinkPayload::Error(e) => {
                            return match e.code {
                                None => Ok(oif),
                                Some(_) => {
                                    let err = e.to_io();
                                    if matches!(
                                        err.raw_os_error(),
                                        Some(
                                            libc::ENETUNREACH
                                                | libc::ESRCH
                                                | libc::EAFNOSUPPORT
                                                | libc::EOPNOTSUPP
                                        )
                                    ) {
                                        Ok(None)
                                    } else {
                                        Err(err)
                                    }
                                }
                            };
                        }
                        NetlinkPayload::InnerMessage(RouteNetlinkMessage::NewRoute(route)) => {
                            if oif.is_none() {
                                oif = route.attributes.iter().find_map(|attr| match attr {
                                    RouteAttribute::Oif(idx) => Some(*idx),
                                    _ => None,
                                });
                            }
                            return Ok(oif);
                        }
                        _ => {}
                    }
                }
            }
        }
    }

    fn ifname(idx: u32) -> Option<String> {
        let mut buf = [0 as libc::c_char; libc::IFNAMSIZ];
        // SAFETY: `buf` has length `IF_NAMESIZE` (`IFNAMSIZ`).
        let ptr = unsafe { libc::if_indextoname(idx, buf.as_mut_ptr()) };
        if ptr.is_null() {
            return None;
        }
        // SAFETY: `if_indextoname` NUL-terminates within `buf`.
        let name = unsafe { std::ffi::CStr::from_ptr(buf.as_ptr()) };
        name.to_str().ok().map(str::to_owned)
    }

    pub(super) fn detect_default_uplink_iface(bypass_mark: u32) -> Option<String> {
        let mut nl = Netlink::open().ok()?;
        let probes = [
            IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1)),
            IpAddr::V6(Ipv6Addr::new(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111)),
        ];
        for dst in probes {
            if let Ok(Some(idx)) = nl.get_route_oif(dst, bypass_mark) {
                if let Some(name) = ifname(idx) {
                    if name != "lo" && name != TUN_DEV_NAME {
                        return Some(name);
                    }
                }
            }
        }
        None
    }

    fn ifindex(name: &str) -> io::Result<u32> {
        let cname = std::ffi::CString::new(name)
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid interface name"))?;
        // SAFETY: `cname` is NUL-terminated.
        let idx = unsafe { libc::if_nametoindex(cname.as_ptr()) };
        if idx == 0 {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("interface {name} not found"),
            ));
        }
        Ok(idx)
    }

    fn build_rule(v6: bool, prio: u32, mark: u32, table: u32) -> RuleMessage {
        let mut msg = RuleMessage::default();
        msg.header.family = if v6 {
            AddressFamily::Inet6
        } else {
            AddressFamily::Inet
        };
        msg.header.action = RuleAction::ToTable;
        msg.attributes.push(RuleAttribute::Priority(prio));
        msg.attributes.push(RuleAttribute::FwMark(mark));
        msg.attributes.push(RuleAttribute::FwMask(mark));
        msg.attributes.push(RuleAttribute::Table(table));
        msg
    }

    fn build_default_route(v6: bool, table: u32, oif: u32) -> RouteMessage {
        let mut msg = RouteMessage::default();
        msg.header.address_family = if v6 {
            AddressFamily::Inet6
        } else {
            AddressFamily::Inet
        };
        msg.header.protocol = RouteProtocol::Static;
        msg.header.scope = RouteScope::Universe;
        msg.header.kind = RouteType::Unicast;
        msg.attributes.push(RouteAttribute::Table(table));
        msg.attributes.push(RouteAttribute::Oif(oif));
        msg
    }

    pub(super) fn dump_bypass_cidrs(
        bypass_indices: &HashSet<u32>,
        exclude_table: u32,
    ) -> io::Result<(Vec<Ipv4Net>, Vec<Ipv6Net>)> {
        let mut nl = Netlink::open()?;
        let mut v4 = BTreeSet::new();
        let mut v6 = BTreeSet::new();

        for family in [AddressFamily::Inet, AddressFamily::Inet6] {
            let mut req = AddressMessage::default();
            req.header.family = family;
            if let Ok(msgs) = nl.dump(RouteNetlinkMessage::GetAddress(req)) {
                for msg in msgs {
                    let RouteNetlinkMessage::NewAddress(addr) = msg else {
                        continue;
                    };
                    if !bypass_indices.contains(&addr.header.index) || addr.header.prefix_len == 0 {
                        continue;
                    }
                    let ip = addr.attributes.iter().find_map(|a| match a {
                        AddressAttribute::Local(ip) | AddressAttribute::Address(ip) => Some(*ip),
                        _ => None,
                    });
                    match ip {
                        Some(IpAddr::V4(ip4)) => {
                            if let Ok(net) = Ipv4Net::new(ip4, addr.header.prefix_len) {
                                v4.insert(net.trunc());
                            }
                        }
                        Some(IpAddr::V6(ip6)) => {
                            if let Ok(net) = Ipv6Net::new(ip6, addr.header.prefix_len) {
                                v6.insert(net.trunc());
                            }
                        }
                        None => {}
                    }
                }
            }

            let mut rreq = RouteMessage::default();
            rreq.header.address_family = family;
            if let Ok(msgs) = nl.dump(RouteNetlinkMessage::GetRoute(rreq)) {
                for msg in msgs {
                    let RouteNetlinkMessage::NewRoute(route) = msg else {
                        continue;
                    };
                    if route.header.kind != RouteType::Unicast
                        || route.header.destination_prefix_length == 0
                    {
                        continue;
                    }
                    let mut oif = None;
                    let mut table = u32::from(route.header.table);
                    let mut dst = None;
                    for attr in &route.attributes {
                        match attr {
                            RouteAttribute::Oif(idx) => oif = Some(*idx),
                            RouteAttribute::Table(t) => table = *t,
                            RouteAttribute::Destination(addr) => dst = Some(addr),
                            _ => {}
                        }
                    }
                    if !should_include_route_in_bypass(table, oif, bypass_indices, exclude_table) {
                        continue;
                    }
                    match dst {
                        Some(RouteAddress::Inet(ip4)) => {
                            if let Ok(net) =
                                Ipv4Net::new(*ip4, route.header.destination_prefix_length)
                            {
                                v4.insert(net.trunc());
                            }
                        }
                        Some(RouteAddress::Inet6(ip6)) => {
                            if let Ok(net) =
                                Ipv6Net::new(*ip6, route.header.destination_prefix_length)
                            {
                                v6.insert(net.trunc());
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
        Ok((v4.into_iter().collect(), v6.into_iter().collect()))
    }

    pub struct KernelTunGuard {
        route_table: u32,
        route_rule_priority: u32,
        intercept_mark: u32,
        use_v6: bool,
        ifindex: u32,
        rules_installed: bool,
        routes_installed: bool,
        torn_down: bool,
    }

    impl KernelTunGuard {
        pub fn setup(
            iface_name: &str,
            plan: &TunAddressPlan,
            use_v6: bool,
            cfg: &DaemonConfig,
            flags: &EffectiveRuntimeFlags,
            uid_filter: &UidFilter,
        ) -> io::Result<Self> {
            let idx = ifindex(iface_name)?;
            let mut nl = Netlink::open()?;

            // 1. Add IPv4 address (+ IPv6 address if enabled).
            let mut addr4 = AddressMessage::default();
            addr4.header.family = AddressFamily::Inet;
            addr4.header.prefix_len = plan.ipv4_subnet.prefix_len();
            addr4.header.index = idx;
            addr4
                .attributes
                .push(AddressAttribute::Address(IpAddr::V4(plan.ipv4_address)));
            addr4
                .attributes
                .push(AddressAttribute::Local(IpAddr::V4(plan.ipv4_address)));
            nl.request(
                RouteNetlinkMessage::NewAddress(addr4),
                NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE,
            )?;

            if use_v6 {
                let mut addr6 = AddressMessage::default();
                addr6.header.family = AddressFamily::Inet6;
                addr6.header.prefix_len = plan.ipv6_subnet.prefix_len();
                addr6.header.index = idx;
                addr6
                    .attributes
                    .push(AddressAttribute::Address(IpAddr::V6(plan.ipv6_address)));
                addr6
                    .attributes
                    .push(AddressAttribute::Local(IpAddr::V6(plan.ipv6_address)));
                if let Err(err) = nl.request(
                    RouteNetlinkMessage::NewAddress(addr6),
                    NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE,
                ) {
                    warn!("failed adding IPv6 address on {iface_name}: {err}");
                }
            }

            // 2. Set MTU and bring link UP.
            let mut link = LinkMessage::default();
            link.header.index = idx;
            link.header.flags = LinkFlags::Up;
            link.header.change_mask = LinkFlags::Up;
            link.attributes.push(LinkAttribute::Mtu(u32::from(TUN_MTU)));
            nl.request(RouteNetlinkMessage::SetLink(link), NLM_F_ACK)?;

            let mut guard = Self {
                route_table: cfg.route_table,
                route_rule_priority: cfg.route_rule_priority,
                intercept_mark: cfg.intercept_mark,
                use_v6,
                ifindex: idx,
                rules_installed: false,
                routes_installed: false,
                torn_down: false,
            };

            // 3. Default routes in dedicated table -> mz0.
            let route4 = build_default_route(false, cfg.route_table, idx);
            nl.request(
                RouteNetlinkMessage::NewRoute(route4),
                NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE,
            )?;
            guard.routes_installed = true;
            if use_v6 {
                let route6 = build_default_route(true, cfg.route_table, idx);
                nl.request(
                    RouteNetlinkMessage::NewRoute(route6),
                    NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE,
                )?;
            }

            // 4. Policy rules matching intercept_mark -> route_table.
            let rule4 = build_rule(
                false,
                cfg.route_rule_priority,
                cfg.intercept_mark,
                cfg.route_table,
            );
            match nl.request(
                RouteNetlinkMessage::NewRule(rule4),
                NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL,
            ) {
                Ok(()) => {}
                Err(e) if e.raw_os_error() == Some(libc::EEXIST) => {}
                Err(e) => {
                    let _ = guard.teardown();
                    return Err(e);
                }
            }
            if use_v6 {
                let rule6 = build_rule(
                    true,
                    cfg.route_rule_priority,
                    cfg.intercept_mark,
                    cfg.route_table,
                );
                guard.rules_installed = true;
                nl.request(
                    RouteNetlinkMessage::NewRule(rule6),
                    NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL,
                )?;
            }
            guard.rules_installed = true;

            // 5. OUTPUT mangle mark rules directing selected app traffic into mz0.
            let bypass_ifaces = effective_bypass_ifaces(
                &cfg.bypass_ifaces,
                Path::new("/sys/class/net"),
                Some(iface_name),
            );
            let (extra_v4, extra_v6) = discover_dynamic_bypass_cidrs(
                &bypass_ifaces,
                cfg.route_table,
                flags.fake_ip_v4,
                flags.fake_ip_v6,
            );
            let bypass_cidrs_v4 =
                merge_cidrs_v4(default_bypass_cidrs_v4(), &extra_v4, flags.fake_ip_v4);
            let bypass_cidrs_v6 =
                merge_cidrs_v6(default_bypass_cidrs_v6(), &extra_v6, flags.fake_ip_v6);
            if let Err(err) = install_tun_iptables_rules(
                false,
                cfg,
                flags,
                uid_filter,
                &bypass_ifaces,
                &bypass_cidrs_v4,
                &bypass_cidrs_v6,
            ) {
                let _ = guard.teardown();
                return Err(err);
            }
            if use_v6 {
                if let Err(err) = install_tun_iptables_rules(
                    true,
                    cfg,
                    flags,
                    uid_filter,
                    &bypass_ifaces,
                    &bypass_cidrs_v4,
                    &bypass_cidrs_v6,
                ) {
                    return Err(err);
                }
            }
            Ok(guard)
        }

        pub fn teardown(&mut self) -> io::Result<()> {
            if self.torn_down {
                return Ok(());
            }
            let mut first_err: Option<io::Error> = None;
            let mut record_err = |err: io::Error| {
                if first_err.is_none() {
                    first_err = Some(err);
                }
            };
            for v6 in [false, true] {
                if v6 && !self.use_v6 {
                    continue;
                }
                if let Err(err) = remove_tun_iptables_rules(v6) {
                    record_err(err);
                }
            }
            match Netlink::open() {
                Ok(mut nl) => {
                    if self.rules_installed {
                        for v6 in [false, true] {
                            if v6 && !self.use_v6 {
                                continue;
                            }
                            let rule = build_rule(
                                v6,
                                self.route_rule_priority,
                                self.intercept_mark,
                                self.route_table,
                            );
                            if let Err(err) =
                                nl.request(RouteNetlinkMessage::DelRule(rule), NLM_F_ACK)
                            {
                                if !is_ignorable_cleanup_error(&err, v6) {
                                    record_err(err);
                                }
                            }
                        }
                    }
                    if self.routes_installed {
                        for v6 in [false, true] {
                            if v6 && !self.use_v6 {
                                continue;
                            }
                            let route = build_default_route(v6, self.route_table, self.ifindex);
                            if let Err(err) =
                                nl.request(RouteNetlinkMessage::DelRoute(route), NLM_F_ACK)
                            {
                                if !is_ignorable_cleanup_error(&err, v6) {
                                    record_err(err);
                                }
                            }
                        }
                    }
                }
                Err(err) if self.rules_installed || self.routes_installed => record_err(err),
                Err(_) => {}
            }
            if let Some(err) = first_err {
                return Err(err);
            }
            self.torn_down = true;
            Ok(())
        }
    }

    impl Drop for KernelTunGuard {
        fn drop(&mut self) {
            let _ = self.teardown();
        }
    }

    fn is_ignorable_cleanup_error(err: &io::Error, v6: bool) -> bool {
        matches!(err.raw_os_error(), Some(libc::ENOENT | libc::ESRCH))
            || (v6
                && matches!(
                    err.raw_os_error(),
                    Some(libc::EAFNOSUPPORT | libc::EOPNOTSUPP | libc::ENOPROTOOPT)
                ))
    }

    pub fn cleanup_stale_tun_rules(
        table: u32,
        prio: u32,
        intercept_mark: u32,
        ipv6: bool,
    ) -> io::Result<()> {
        for v6 in [false, true] {
            if !v6 || ipv6 {
                remove_tun_iptables_rules(v6)?;
            }
        }
        // mz0 is non-persistent. Its routes vanish with the device; never
        // delete unrelated defaults by specifying only a routing table.
        let mut nl = Netlink::open()?;
        for v6 in [false, true] {
            if v6 && !ipv6 {
                continue;
            }
            let rule = build_rule(v6, prio, intercept_mark, table);
            match nl.request(RouteNetlinkMessage::DelRule(rule), NLM_F_ACK) {
                Ok(()) => {}
                Err(err) if is_ignorable_cleanup_error(&err, v6) => {}
                Err(err) => return Err(err),
            }
        }
        Ok(())
    }

    fn install_tun_iptables_rules(
        v6: bool,
        cfg: &DaemonConfig,
        flags: &EffectiveRuntimeFlags,
        uid_filter: &UidFilter,
        bypass_ifaces: &[String],
        bypass_cidrs_v4: &[Ipv4Net],
        bypass_cidrs_v6: &[Ipv6Net],
    ) -> io::Result<()> {
        let cmd = if v6 { "ip6tables" } else { "iptables" };
        let restore_cmd = if v6 {
            "ip6tables-restore"
        } else {
            "iptables-restore"
        };
        let chain = if v6 { TUN_CHAIN_V6 } else { TUN_CHAIN_V4 };
        let script = render_tun_iptables_script(
            v6,
            cfg,
            flags,
            uid_filter,
            bypass_ifaces,
            bypass_cidrs_v4,
            bypass_cidrs_v6,
        );
        run_iptables_restore(restore_cmd, &script)?;
        if run_cmd_android_fallback(cmd, &["-t", "mangle", "-C", "OUTPUT", "-j", chain]).is_err() {
            run_cmd_android_fallback(cmd, &["-t", "mangle", "-A", "OUTPUT", "-j", chain])?;
        }
        Ok(())
    }

    fn remove_tun_iptables_rules(v6: bool) -> io::Result<()> {
        let cmd = if v6 { "ip6tables" } else { "iptables" };
        let chain = if v6 { TUN_CHAIN_V6 } else { TUN_CHAIN_V4 };
        remove_output_chain(chain, |args| run_cmd_android_fallback_output(cmd, args))
    }

    fn run_iptables_restore(cmd: &str, script: &str) -> io::Result<()> {
        use std::io::Write;
        use std::process::Stdio;
        let candidates = if cfg!(target_os = "android") {
            vec![cmd.to_owned(), format!("/system/bin/{cmd}")]
        } else {
            vec![cmd.to_owned()]
        };
        let mut last_err = None;
        for bin in candidates {
            match Command::new(&bin)
                .args(["--noflush", "-w"])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::piped())
                .spawn()
            {
                Ok(mut child) => {
                    if let Some(mut stdin) = child.stdin.take() {
                        stdin.write_all(script.as_bytes())?;
                    }
                    let out = child.wait_with_output()?;
                    if out.status.success() {
                        return Ok(());
                    }
                    last_err = Some(io::Error::other(format!(
                        "{bin} failed: {}",
                        String::from_utf8_lossy(&out.stderr).trim()
                    )));
                    break;
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => last_err = Some(e),
                Err(e) => return Err(e),
            }
        }
        Err(last_err.unwrap_or_else(|| io::Error::other("iptables-restore unavailable")))
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub use tun_routing::{cleanup_stale_tun_rules, KernelTunGuard};

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub struct KernelTunGuard;

#[cfg(not(any(target_os = "linux", target_os = "android")))]
impl KernelTunGuard {
    pub fn setup(
        _iface_name: &str,
        _plan: &TunAddressPlan,
        _use_v6: bool,
        _cfg: &DaemonConfig,
        _flags: &EffectiveRuntimeFlags,
        _uid_filter: &UidFilter,
    ) -> io::Result<Self> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "Kernel TUN is only supported on Linux/Android",
        ))
    }

    pub fn teardown(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn cleanup_stale_tun_rules(
    _table: u32,
    _prio: u32,
    _intercept_mark: u32,
    _ipv6: bool,
) -> io::Result<()> {
    Ok(())
}

// -----------------------------------------------------------------------------
// Ownership-tracked network state & system proxy guard
// -----------------------------------------------------------------------------

const OWNED_STATE_REL: &str = "state/owned_network.json";

fn legacy_dual_stack() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct OwnedRuleSpec {
    #[serde(default = "legacy_dual_stack")]
    ipv6: bool,
    #[serde(default)]
    owner_pid: Option<u32>,
    pub route_table: u32,
    pub route_rule_priority: u32,
    pub intercept_mark: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct OwnedSystemProxyState {
    pub applied_value: String,
    #[serde(deserialize_with = "Option::deserialize")]
    pub previous_http_proxy: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    pub previous_host: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    pub previous_port: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    pub previous_exclusion: Option<String>,
    // Absent in records written by older releases. Entries for the three
    // linked keys may be changed asynchronously by SettingsProvider.
    #[serde(default)]
    applied: Option<[Option<String>; 4]>,
    // Restoring http_proxy can itself overwrite a companion key. Capture
    // user edits before issuing that write so a crash cannot lose them.
    #[serde(default)]
    restore_target: Option<[Option<String>; 4]>,
    #[serde(default)]
    restored: [bool; 4],
    #[serde(default)]
    clearing: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct OwnedNetworkState {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tproxy: Option<OwnedRuleSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tun: Option<OwnedRuleSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub system_proxy: Option<OwnedSystemProxyState>,
}

impl OwnedNetworkState {
    fn is_empty(&self) -> bool {
        self.tproxy.is_none() && self.tun.is_none() && self.system_proxy.is_none()
    }
}

pub fn owned_state_path(data_dir: &Path) -> PathBuf {
    data_dir.join(OWNED_STATE_REL)
}

fn load_owned_state(path: &Path) -> io::Result<OwnedNetworkState> {
    let raw = crate::storage::read_optional_text(path).map_err(io::Error::other)?;
    match raw {
        None => Ok(OwnedNetworkState::default()),
        Some(text) => {
            let state: OwnedNetworkState = serde_json::from_str(&text)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            let invalid_rules = [&state.tun, &state.tproxy]
                .into_iter()
                .flatten()
                .any(|spec| {
                    spec.route_table == 0
                        || spec.route_rule_priority == 0
                        || spec.intercept_mark == 0
                        || spec.owner_pid == Some(0)
                });
            let invalid_proxy = state.system_proxy.as_ref().is_some_and(|proxy| {
                proxy
                    .applied_value
                    .strip_prefix("127.0.0.1:")
                    .and_then(|port| port.parse::<u16>().ok())
                    .is_none_or(|port| port == 0)
            });
            if state.is_empty() || invalid_rules || invalid_proxy {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Invalid network ownership record",
                ));
            }
            Ok(state)
        }
    }
}

fn save_owned_state(path: &Path, state: &OwnedNetworkState) -> io::Result<()> {
    if state.is_empty() {
        return match std::fs::remove_file(path) {
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(()),
            other => other,
        };
    }
    if let Some(parent) = path.parent() {
        ensure_private_dir(parent).map_err(|e| io::Error::other(format!("{e:#}")))?;
    }
    let encoded = serde_json::to_string_pretty(state)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    write_text_atomic(path, &encoded).map_err(|e| io::Error::other(format!("{e:#}")))
}

pub fn mark_tproxy_owned(data_dir: &Path, cfg: &DaemonConfig, ipv6: bool) -> io::Result<()> {
    let path = owned_state_path(data_dir);
    let mut state = load_owned_state(&path)?;
    if state.tproxy.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "pending network cleanup",
        ));
    }
    check_tproxy_namespace(None)?;
    state.tproxy = Some(OwnedRuleSpec {
        ipv6,
        owner_pid: Some(std::process::id()),
        route_table: cfg.route_table,
        route_rule_priority: cfg.route_rule_priority,
        intercept_mark: cfg.intercept_mark,
    });
    save_owned_state(&path, &state)
}

pub fn clear_tproxy_owned(data_dir: &Path) -> io::Result<()> {
    let path = owned_state_path(data_dir);
    let mut state = load_owned_state(&path)?;
    check_tproxy_namespace(None)?;
    state.tproxy = None;
    save_owned_state(&path, &state)
}

pub fn mark_tun_owned(data_dir: &Path, cfg: &DaemonConfig, ipv6: bool) -> io::Result<()> {
    let path = owned_state_path(data_dir);
    let mut state = load_owned_state(&path)?;
    if state.tun.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "pending network cleanup",
        ));
    }
    for (cmd, chain) in [("iptables", "MZ_TUN_OUT4"), ("ip6tables", "MZ_TUN_OUT6")] {
        if !ipv6 && cmd == "ip6tables" {
            continue;
        }
        let listing = run_cmd_android_fallback_output(cmd, &["-t", "mangle", "-S"])?;
        if listing.split_whitespace().any(|word| word == chain) {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "TUN chain is already in use",
            ));
        }
    }
    state.tun = Some(OwnedRuleSpec {
        ipv6,
        owner_pid: Some(std::process::id()),
        route_table: cfg.route_table,
        route_rule_priority: cfg.route_rule_priority,
        intercept_mark: cfg.intercept_mark,
    });
    save_owned_state(&path, &state)
}

pub fn clear_tun_owned(data_dir: &Path) -> io::Result<()> {
    let path = owned_state_path(data_dir);
    let mut state = load_owned_state(&path)?;
    state.tun = None;
    save_owned_state(&path, &state)
}

pub trait SystemProxyBackend: Send + Sync {
    fn get_global(&self, key: &str) -> io::Result<Option<String>>;
    fn put_global(&self, key: &str, value: &str) -> io::Result<()>;
    fn delete_global(&self, key: &str) -> io::Result<()>;
}

pub struct AndroidSettingsBackend;

impl SystemProxyBackend for AndroidSettingsBackend {
    fn get_global(&self, key: &str) -> io::Result<Option<String>> {
        #[cfg(target_os = "android")]
        {
            let out = run_cmd_android_fallback_output("settings", &["get", "global", key])?;
            let val = out.trim().to_owned();
            if val == "null" {
                Ok(None)
            } else {
                Ok(Some(val))
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = key;
            Ok(None)
        }
    }

    fn put_global(&self, key: &str, value: &str) -> io::Result<()> {
        #[cfg(target_os = "android")]
        {
            run_cmd_android_fallback("settings", &["put", "global", key, value])
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (key, value);
            Ok(())
        }
    }

    fn delete_global(&self, key: &str) -> io::Result<()> {
        #[cfg(target_os = "android")]
        {
            run_cmd_android_fallback("settings", &["delete", "global", key])
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = key;
            Ok(())
        }
    }
}

const PROXY_KEYS: [&str; 4] = [
    "http_proxy",
    "global_http_proxy_host",
    "global_http_proxy_port",
    "global_http_proxy_exclusion_list",
];

fn read_proxy(backend: &dyn SystemProxyBackend) -> io::Result<[Option<String>; 4]> {
    Ok([
        backend.get_global(PROXY_KEYS[0])?,
        backend.get_global(PROXY_KEYS[1])?,
        backend.get_global(PROXY_KEYS[2])?,
        backend.get_global(PROXY_KEYS[3])?,
    ])
}

impl OwnedSystemProxyState {
    fn previous(&self) -> [Option<String>; 4] {
        [
            self.previous_http_proxy.clone(),
            self.previous_host.clone(),
            self.previous_port.clone(),
            self.previous_exclusion.clone(),
        ]
    }

    // Android may mirror writes of http_proxy into these settings after
    // the original command returned. Only recognize the exact mirrored values.
    fn mirrored(primary: &str, index: usize, value: &Option<String>) -> bool {
        let Some((host, port)) = primary.rsplit_once(':') else {
            return false;
        };
        match index {
            0 => value.as_deref() == Some(primary),
            1 => value.as_deref() == Some(host),
            2 => value.as_deref() == Some(port),
            3 => value.as_deref().unwrap_or_default().is_empty(),
            _ => false,
        }
    }

    fn linked(&self, index: usize, value: &Option<String>) -> bool {
        Self::mirrored(&self.applied_value, index, value)
    }

    fn still_owned(&self, index: usize, value: &Option<String>) -> bool {
        self.linked(index, value)
            || self
                .applied
                .as_ref()
                .is_some_and(|applied| applied[index] == *value)
            || (index == 0 && self.clearing && value.as_deref() == Some(":0"))
            || (index > 0
                && self.restore_target.is_some()
                && Self::mirrored(
                    self.previous_http_proxy.as_deref().unwrap_or(":0"),
                    index,
                    value,
                ))
    }
}

pub struct SystemProxyGuard {
    state_path: PathBuf,
    backend: Arc<dyn SystemProxyBackend>,
    active: bool,
}

impl SystemProxyGuard {
    pub fn enable(data_dir: &Path, mixed_port: u16) -> io::Result<Self> {
        let state_path = owned_state_path(data_dir);
        let backend: Arc<dyn SystemProxyBackend> = Arc::new(AndroidSettingsBackend);
        #[cfg(target_os = "android")]
        {
            let guard = Self::enable_with_backend(state_path, mixed_port, backend)?;
            info!("Android global http_proxy set to 127.0.0.1:{mixed_port}");
            Ok(guard)
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = mixed_port;
            debug!("SystemProxyGuard::enable is a no-op outside Android");
            Ok(Self {
                state_path,
                backend,
                active: false,
            })
        }
    }

    pub fn enable_with_backend(
        state_path: PathBuf,
        mixed_port: u16,
        backend: Arc<dyn SystemProxyBackend>,
    ) -> io::Result<Self> {
        let mut state = load_owned_state(&state_path)?;
        if state.system_proxy.is_some() {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "Previous system proxy restoration pending",
            ));
        }
        let applied_value = format!("127.0.0.1:{mixed_port}");
        let [previous_http_proxy, previous_host, previous_port, previous_exclusion] =
            read_proxy(backend.as_ref())?;
        state.system_proxy = Some(OwnedSystemProxyState {
            applied_value: applied_value.clone(),
            previous_http_proxy,
            previous_host,
            previous_port,
            previous_exclusion,
            applied: None,
            restore_target: None,
            restored: [false; 4],
            clearing: false,
        });
        // Persist intent before writing. A command error may come after the
        // system accepted the write, so leave the record for recovery.
        save_owned_state(&state_path, &state)?;
        backend.put_global(PROXY_KEYS[0], &applied_value)?;
        let observed = read_proxy(backend.as_ref())?;
        if observed[0].as_ref() != Some(&applied_value) {
            return Err(io::Error::other("Android did not confirm http_proxy"));
        }
        let owned = state.system_proxy.as_mut().unwrap();
        let mut applied = owned.previous();
        for i in 0..4 {
            if owned.linked(i, &observed[i]) {
                applied[i] = observed[i].clone();
            }
        }
        owned.applied = Some(applied);
        save_owned_state(&state_path, &state)?;
        Ok(Self {
            state_path,
            backend,
            active: true,
        })
    }

    pub fn is_active(&self) -> bool {
        self.active
    }

    pub fn disable(&mut self) {
        if !self.active {
            return;
        }
        let outcome = restore_owned_system_proxy(&self.state_path, self.backend.as_ref());
        if outcome != RestoreOutcome::DeferredRetry {
            self.active = false;
        }
    }
}

impl Drop for SystemProxyGuard {
    fn drop(&mut self) {
        self.disable();
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RestoreOutcome {
    NotOwned,
    Restored,
    ExternalOverridePreserved,
    DeferredRetry,
}

/// Restore or remove `http_proxy` ONLY if `owned_network.json` records it as
/// owned by this daemon and the current Android setting still matches what we
/// wrote. Read or write errors preserve `owned_network.json` for retry instead
/// of silently discarding recovery state; external settings are never clobbered.
pub fn restore_owned_system_proxy(
    state_path: &Path,
    backend: &dyn SystemProxyBackend,
) -> RestoreOutcome {
    match try_restore_proxy(state_path, backend) {
        Ok(outcome) => outcome,
        Err(err) => {
            warn!("System proxy recovery pending: {err}");
            RestoreOutcome::DeferredRetry
        }
    }
}

fn try_restore_proxy(path: &Path, backend: &dyn SystemProxyBackend) -> io::Result<RestoreOutcome> {
    let mut state = load_owned_state(path)?;
    let Some(mut owned) = state.system_proxy.clone() else {
        return Ok(RestoreOutcome::NotOwned);
    };
    let original = owned.previous();
    let observed = read_proxy(backend)?;
    if owned.restored[0] && observed[0] != original[0] {
        state.system_proxy = None;
        save_owned_state(path, &state)?;
        return Ok(RestoreOutcome::ExternalOverridePreserved);
    }
    let mut previous = owned
        .restore_target
        .clone()
        .unwrap_or_else(|| original.clone());
    if !owned.restored[0] && observed[0] != original[0] && owned.still_owned(0, &observed[0]) {
        for i in 1..4 {
            if observed[i] != original[i] && !owned.still_owned(i, &observed[i]) {
                previous[i] = observed[i].clone();
            }
        }
        owned.restore_target = Some(previous.clone());
        state.system_proxy = Some(owned.clone());
        save_owned_state(path, &state)?;
    }
    let mut external = previous != original;
    for (i, key) in PROXY_KEYS.iter().enumerate() {
        if owned.restored[i] {
            continue;
        }
        let current = backend.get_global(key)?;
        // If the primary field has already been restored, resume companion
        // recovery. If a user took it over, leave the entire new proxy alone.
        if current != previous[i] {
            if !owned.still_owned(i, &current)
                || (observed[i] != previous[i] && !owned.still_owned(i, &observed[i]))
            {
                external = true;
                if i == 0 {
                    break;
                }
            } else {
                if i == 0 && previous[i].is_none() && current.as_deref() != Some(":0") {
                    owned.clearing = true;
                    state.system_proxy = Some(owned.clone());
                    save_owned_state(path, &state)?;
                    backend.put_global(key, ":0")?;
                    if backend.get_global(key)?.as_deref() != Some(":0") {
                        return Err(io::Error::other("Proxy clear not confirmed"));
                    }
                }
                match previous[i].as_deref() {
                    Some(value) => backend.put_global(key, value)?,
                    None => backend.delete_global(key)?,
                }
                if backend.get_global(key)? != previous[i] {
                    return Err(io::Error::other(format!("Restore not confirmed: {key}")));
                }
            }
        }
        owned.restored[i] = true;
        state.system_proxy = Some(owned.clone());
        save_owned_state(path, &state)?;
    }
    state.system_proxy = None;
    save_owned_state(path, &state)?;
    Ok(if external {
        RestoreOutcome::ExternalOverridePreserved
    } else {
        RestoreOutcome::Restored
    })
}

// Read back actual mangle state. A failed command is never proof that a
// rule was absent, and a zero exit alone is not proof of removal.
fn remove_output_chain(
    chain: &str,
    mut run: impl FnMut(&[&str]) -> io::Result<String>,
) -> io::Result<()> {
    let inspect = |listing: &str| {
        let mut jumps = 0;
        let mut exists = false;
        for line in listing.lines() {
            let parts = line.split_whitespace().collect::<Vec<_>>();
            if parts == ["-A", "OUTPUT", "-j", chain] {
                jumps += 1;
            }
            if parts == ["-N", chain] {
                exists = true;
            }
        }
        (jumps, exists)
    };
    let query = ["-t", "mangle", "-S"];
    let (jumps, exists) = inspect(&run(&query)?);
    for _ in 0..jumps {
        run(&["-t", "mangle", "-D", "OUTPUT", "-j", chain])?;
    }
    if exists {
        run(&["-t", "mangle", "-F", chain])?;
        run(&["-t", "mangle", "-X", chain])?;
    }
    if inspect(&run(&query)?) != (0, false) {
        return Err(io::Error::other(format!("Incomplete cleanup of {chain}")));
    }
    Ok(())
}

fn run_cmd_android_fallback_output(cmd: &str, args: &[&str]) -> io::Result<String> {
    let run = |bin: &str| {
        let out = Command::new(bin).args(args).output()?;
        if out.status.success() {
            Ok(String::from_utf8_lossy(&out.stdout).into_owned())
        } else {
            Err(io::Error::other(format!(
                "{bin} {:?} exited {:?}: {}",
                args,
                out.status.code(),
                String::from_utf8_lossy(&out.stderr).trim()
            )))
        }
    };
    match run(cmd) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => run(&format!("/system/bin/{cmd}")),
        other => other,
    }
}

fn run_cmd_android_fallback(cmd: &str, args: &[&str]) -> io::Result<()> {
    let run = |bin: &str| {
        let out = Command::new(bin).args(args).output()?;
        if out.status.success() {
            Ok(())
        } else {
            Err(io::Error::other(format!(
                "{bin} {:?} exited {:?}: {}",
                args,
                out.status.code(),
                String::from_utf8_lossy(&out.stderr).trim()
            )))
        }
    };
    match run(cmd) {
        Err(e) if cfg!(target_os = "android") && e.kind() == io::ErrorKind::NotFound => {
            run(&format!("/system/bin/{cmd}"))
        }
        other => other,
    }
}

// The upstream crash sweeper can remove stale names from other instances
// and does not report all backend errors. Refuse foreign resources before
// calling it and verify that no owned entries remain afterwards.
fn check_tproxy_namespace(owner: Option<u32>) -> io::Result<()> {
    let mut checked = false;
    for (cmd, args) in [
        ("iptables", &["-t", "mangle", "-S"][..]),
        ("ip6tables", &["-t", "mangle", "-S"][..]),
        ("nft", &["list", "tables"][..]),
    ] {
        let listing = match run_cmd_android_fallback_output(cmd, args) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            other => other?,
        };
        checked = true;
        check_tproxy_listing(&listing, owner)?;
    }
    if !checked {
        return Err(io::Error::other("Cannot inspect TPROXY firewall"));
    }
    Ok(())
}

fn check_tproxy_listing(listing: &str, owner: Option<u32>) -> io::Result<()> {
    for word in listing.split_whitespace() {
        if let Some(pid) = managed_tproxy_pid(word) {
            // A legacy record lacks a PID. It cannot authorize sweeping an
            // arbitrary installation's stale chains or probe tables.
            if owner != Some(pid) {
                return Err(io::Error::other(format!(
                    "TPROXY resource still present: {word}"
                )));
            }
        }
    }
    Ok(())
}

fn managed_tproxy_pid(name: &str) -> Option<u32> {
    let rest = [
        "MZ_TPO_",
        "MZ_TPP_",
        "MZ_TPM_",
        "MZ_TPD_",
        "MZ_TPL_",
        "MZ_TPE_",
        "meowz_tproxy4_probe_",
        "meowz_tproxy6_probe_",
        "meowz_tproxy4_",
        "meowz_tproxy6_",
    ]
    .iter()
    .find_map(|prefix| name.strip_prefix(prefix))?;
    let (pid, seq) = rest.split_once('_')?;
    seq.parse::<u32>().ok()?;
    pid.parse().ok()
}

/// Recover ONLY resources explicitly recorded in `<data_dir>/state/owned_network.json`.
/// On a clean cold start or when no proxy was enabled, this is a strict no-op.
/// Entries whose cleanup fails stay recorded so a subsequent recovery retries them.
pub fn cleanup_owned_network_state(data_dir: &Path, cfg: &DaemonConfig) -> io::Result<()> {
    cleanup_owned_network_state_with_backend(data_dir, cfg, &AndroidSettingsBackend)
}

pub fn pending_cleanup(data_dir: &Path) -> Vec<String> {
    let Ok(state) = load_owned_state(&owned_state_path(data_dir)) else {
        return vec!["ownership_record".into()];
    };
    let mut pending = Vec::new();
    if state.tproxy.is_some() {
        pending.push("tproxy".into());
    }
    if state.tun.is_some() {
        pending.push("tun".into());
    }
    if state.system_proxy.is_some() {
        pending.push("system_proxy".into());
    }
    pending
}

pub fn cleanup_owned_network_state_with_backend(
    data_dir: &Path,
    _cfg: &DaemonConfig,
    backend: &dyn SystemProxyBackend,
) -> io::Result<()> {
    let path = owned_state_path(data_dir);
    let mut state = load_owned_state(&path)?;
    if state.is_empty() {
        return Ok(());
    }
    let mut failures = Vec::new();
    if let Some(spec) = state.tproxy.as_ref() {
        match check_tproxy_namespace(spec.owner_pid)
            .and_then(|_| {
                TproxyFirewall::cleanup_stale(
                    spec.route_table,
                    spec.route_rule_priority,
                    (spec.intercept_mark, spec.intercept_mark),
                )
            })
            .and_then(|_| check_tproxy_namespace(None))
        {
            Ok(()) => {
                state.tproxy = None;
                save_owned_state(&path, &state)?;
            }
            Err(err) => failures.push(format!("TPROXY: {err}")),
        }
    }
    if let Some(spec) = state.tun.as_ref() {
        match cleanup_stale_tun_rules(
            spec.route_table,
            spec.route_rule_priority,
            spec.intercept_mark,
            spec.ipv6,
        ) {
            Ok(()) => {
                state.tun = None;
                save_owned_state(&path, &state)?;
            }
            Err(err) => failures.push(format!("TUN: {err}")),
        }
    }
    if state.system_proxy.is_some() {
        if let Err(e) = try_restore_proxy(&path, backend) {
            failures.push(format!("system proxy: {e}"));
        }
    }
    if failures.is_empty() {
        Ok(())
    } else {
        Err(io::Error::other(failures.join(", ")))
    }
}

/// Never sweep namespaces when this installation has no ownership record.
pub fn cleanup_for_uninstall(data_dir: &Path, cfg: &DaemonConfig) -> io::Result<()> {
    cleanup_owned_network_state(data_dir, cfg)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserved_mark_keeps_netd_low_bits_intact() {
        let netd = 0x000d_1234u32;
        let bypass = 0x0010_0000u32;
        let intercept = 0x0020_0000u32;
        let marked = compute_preserved_mark(netd, bypass, bypass);
        assert_eq!(marked & NETD_FWMARK_MASK, netd);
        assert_eq!(marked & bypass, bypass);
        let cleared = compute_preserved_mark(marked | intercept, 0, intercept);
        assert_eq!(cleared & NETD_FWMARK_MASK, netd);
        assert_eq!(cleared & bypass, bypass);
        assert_eq!(cleared & intercept, 0);
    }

    #[test]
    fn cache_never_authorizes_previous_install_even_during_refresh_interval() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("packages.list");
        std::fs::write(&path, "app.a 10123\n").unwrap();
        let cache = PackageUidCache::new(&path);
        assert_eq!(cache.uid_for_package("app.a"), Some(10123));
        std::fs::remove_file(&path).unwrap();
        assert_eq!(cache.uid_for_package("app.a"), None);
        std::fs::write(&path, "app.a 10124\n").unwrap();
        assert_eq!(cache.uid_for_package("app.a"), Some(10124));
    }

    #[test]
    fn filtered_plans_never_intercept_dns_or_fake_ip_before_uid_checks() {
        let flags = EffectiveRuntimeFlags {
            dns_hijacking: true,
            block_udp_443: false,
            ipv6_enabled: true,
            fake_ip_v4: Some("28.0.0.0/8".parse().unwrap()),
            fake_ip_v6: Some("fc00::/64".parse().unwrap()),
            require_geoip: false,
            dns_proxy_checks: meowz_config::DnsProxyChecks::None,
        };
        let cfg = DaemonConfig::default();
        for filter in [
            UidFilter::Exclude(vec![(10123, 10123)]),
            UidFilter::Allow(vec![(10124, 10124)]),
        ] {
            let plan = build_tproxy_firewall_plan_with_bypass(
                &cfg,
                7893,
                true,
                &flags,
                filter.clone(),
                vec![],
                &[],
                &[],
            );
            assert_eq!(plan.uid_filter, filter);
            assert!(!plan.dns_hijack && plan.block_ports.is_empty());
            assert!(plan.fake_ip_v4.is_none() && plan.fake_ip_v6.is_none());
            for v6 in [false, true] {
                let script = render_tun_iptables_script(v6, &cfg, &flags, &filter, &[], &[], &[]);
                assert!(!script.contains("--dport 53") && !script.contains("--dport 853"));
                assert!(script.contains("--uid-owner 101"));
                assert!(!script.contains("/8 -j MARK") && !script.contains("/64 -j MARK"));
            }
        }
    }

    #[test]
    fn per_app_requires_a_complete_current_package_table() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("packages.list");
        let cache = PackageUidCache::new(&path);
        for mode in ["proxy", "bypass"] {
            let mut policy = KsuPerAppDto {
                mode: mode.into(),
                packages: vec![],
            };
            assert_eq!(
                build_per_app_policy(&policy, &cache).unwrap().0,
                UidFilter::All
            );
            policy.packages = vec!["app.a".into(), "app.b".into()];
            assert!(build_per_app_policy(&policy, &cache).is_err());
            for bad in [
                "",
                "app.a 10001",
                "app.a 10001\napp.b x",
                "app.a 10001\napp.b 10002\napp.a 10003",
            ] {
                std::fs::write(&path, bad).unwrap();
                assert!(build_per_app_policy(&policy, &cache).is_err());
            }
            std::fs::write(&path, "app.a 10001\napp.b 10002").unwrap();
            assert!(build_per_app_policy(&policy, &cache).is_ok());
            std::fs::remove_file(&path).unwrap();
            assert!(build_per_app_policy(&policy, &cache).is_err());
        }
    }

    #[test]
    fn reinstall_and_second_user_cannot_expand_an_existing_allow_list() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("users/10")).unwrap();
        let path = dir.path().join("packages.list");
        std::fs::write(&path, "app.a 10123").unwrap();
        let cache = PackageUidCache::new(&path);
        let mut policy = KsuPerAppDto {
            mode: "proxy".into(),
            packages: vec!["app.a".into()],
        };
        let (filter, predicate) = build_per_app_policy(&policy, &cache).unwrap();
        assert_eq!(filter, UidFilter::Allow(vec![(10123, 10123)]));
        let pred = predicate.unwrap();
        let mut meta = meowz_common::Metadata {
            uid: Some(10123),
            ..Default::default()
        };
        assert!(!pred(&meta));
        meta.uid = Some(1010123);
        assert!(pred(&meta));
        policy.mode = "bypass".into();
        let (filter, bypass) = build_per_app_policy(&policy, &cache).unwrap();
        assert_eq!(
            filter,
            UidFilter::Exclude(vec![(10123, 10123), (1010123, 1010123)])
        );
        assert!(bypass.unwrap()(&meta));
        std::fs::write(&path, "app.a 10124\nother 10123").unwrap();
        meta.uid = Some(10123);
        assert!(pred(&meta));
        meta.uid = Some(10124);
        assert!(pred(&meta));
    }

    #[test]
    fn packages_list_and_per_app_policy_work_with_multi_user_uids() {
        let dir = tempfile::tempdir().unwrap();
        let pkg_list = dir.path().join("packages.list");
        std::fs::write(
            &pkg_list,
            "com.example.allowed 10123 0 /data/user/0/com.example.allowed default:targetSdkVersion=35\n\
             com.example.blocked 10456 0 /data/user/0/com.example.blocked default:targetSdkVersion=35\n",
        )
        .unwrap();
        let cache = PackageUidCache::new(pkg_list);
        assert_eq!(cache.uid_for_package("com.example.allowed"), Some(10123));
        assert_eq!(
            cache.package_for_uid(110123).as_deref(),
            Some("com.example.allowed")
        );

        let (filter_allow, pred_allow) = build_per_app_policy(
            &KsuPerAppDto {
                mode: "proxy".into(),
                packages: vec!["com.example.allowed".into()],
            },
            &cache,
        )
        .unwrap();
        assert_eq!(filter_allow, UidFilter::Allow(vec![(10123, 10123)]));
        let pred = pred_allow.unwrap();
        let mut meta = meowz_common::Metadata {
            uid: Some(10123),
            ..Default::default()
        };
        assert!(!pred(&meta));
        meta.uid = Some(10456);
        assert!(pred(&meta));

        let (filter_excl, pred_excl) = build_per_app_policy(
            &KsuPerAppDto {
                mode: "bypass".into(),
                packages: vec!["com.example.blocked".into()],
            },
            &cache,
        )
        .unwrap();
        assert_eq!(filter_excl, UidFilter::Exclude(vec![(10456, 10456)]));
        let pred = pred_excl.unwrap();
        meta.uid = Some(110456);
        assert!(pred(&meta));
        meta.uid = Some(10123);
        assert!(!pred(&meta));
    }

    #[test]
    fn discover_local_bypass_ifaces_detects_bridges_tuns_and_excludes_uplinks() {
        let dir = tempfile::tempdir().unwrap();
        let net = dir.path();
        for name in [
            "lo",
            "mz0",
            "wlan0",
            "rmnet_data0",
            "eth0",
            "ztre4rytxk",
            "lxcbr0",
            "customovl0",
            "custombr9",
        ] {
            std::fs::create_dir_all(net.join(name)).unwrap();
        }
        std::fs::write(net.join("ztre4rytxk/tun_flags"), "0x1001\n").unwrap();
        std::fs::write(net.join("customovl0/tun_flags"), "0x1001\n").unwrap();
        std::fs::create_dir_all(net.join("lxcbr0/bridge")).unwrap();
        std::fs::create_dir_all(net.join("custombr9/bridge")).unwrap();

        let discovered = discover_local_bypass_ifaces(net, Some("mz0"));
        assert_eq!(
            discovered,
            vec!["custombr9", "customovl0", "lxcbr0", "ztre4rytxk"]
        );

        let merged =
            effective_bypass_ifaces(&DaemonConfig::default().bypass_ifaces, net, Some("mz0"));
        assert!(merged.iter().any(|i| i == "ztre4rytxk"));
        assert!(merged.iter().any(|i| i == "lxcbr0"));
        assert!(!merged.iter().any(|i| i == "lo"));
        assert!(!merged.iter().any(|i| i == "mz0"));
        assert!(!merged.iter().any(|i| i == "wlan0"));
        assert!(!merged.iter().any(|i| i == "rmnet_data0"));
        assert!(!merged.iter().any(|i| i == "eth0"));
    }

    #[test]
    fn tproxy_and_tun_rules_bypass_ztre4rytxk_lxcbr0_and_rt_subnets() {
        let cfg = DaemonConfig::default();
        let flags = EffectiveRuntimeFlags {
            dns_hijacking: true,
            block_udp_443: false,
            ipv6_enabled: false,
            fake_ip_v4: Some("28.0.0.0/8".parse().unwrap()),
            fake_ip_v6: None,
            require_geoip: false,
            dns_proxy_checks: meowz_config::DnsProxyChecks::None,
        };
        let bypass_ifaces = vec!["rt*".into(), "ztre4rytxk".into(), "lxcbr0".into()];
        let extra_v4: Vec<Ipv4Net> = vec![
            "198.18.42.0/24".parse().unwrap(),
            "28.1.0.0/16".parse().unwrap(), // overlaps fake_ip_v4 -> must be dropped
        ];
        let plan = build_tproxy_firewall_plan_with_bypass(
            &cfg,
            7893,
            false,
            &flags,
            UidFilter::All,
            bypass_ifaces.clone(),
            &extra_v4,
            &[],
        );
        assert_eq!(plan.route_table, 251);
        assert_eq!(plan.route_rule_priority, 9600);
        assert!(plan.bypass_ifaces.contains(&"ztre4rytxk".to_owned()));
        assert!(plan.bypass_ifaces.contains(&"lxcbr0".to_owned()));
        assert!(plan
            .bypass_cidrs_v4
            .contains(&"198.18.42.0/24".parse().unwrap()));
        assert!(!plan
            .bypass_cidrs_v4
            .contains(&"28.1.0.0/16".parse().unwrap()));

        let tun_script = render_tun_iptables_script(
            false,
            &cfg,
            &flags,
            &UidFilter::All,
            &bypass_ifaces,
            &plan.bypass_cidrs_v4,
            &plan.bypass_cidrs_v6,
        );
        assert!(tun_script.contains("-o ztre4rytxk -j RETURN"));
        assert!(tun_script.contains("-o lxcbr0 -j RETURN"));
        assert!(tun_script.contains("-d 198.18.42.0/24 -j RETURN"));
        assert!(tun_script
            .contains("-o lo -m mark --mark 0x200000/0x200000 -j MARK --set-xmark 0x0/0x200000"));
        assert!(!tun_script.contains("-d 28.1.0.0/16 -j RETURN"));
    }

    struct MockSettings {
        values: Mutex<HashMap<String, String>>,
        writes: Mutex<usize>,
        mirror_primary: Mutex<bool>,
        fail_key: Mutex<Option<(&'static str, &'static str)>>,
        fail_reads: Mutex<bool>,
        fail_writes: Mutex<bool>,
    }

    impl MockSettings {
        fn new(initial: &[(&str, &str)]) -> Arc<Self> {
            let mut map = HashMap::new();
            for &(k, v) in initial {
                map.insert(k.to_owned(), v.to_owned());
            }
            Arc::new(Self {
                values: Mutex::new(map),
                writes: Mutex::new(0),
                mirror_primary: Mutex::new(false),
                fail_key: Mutex::new(None),
                fail_reads: Mutex::new(false),
                fail_writes: Mutex::new(false),
            })
        }

        fn set_fail_reads(&self, fail: bool) {
            *self.fail_reads.lock() = fail;
        }

        fn set_fail_writes(&self, fail: bool) {
            *self.fail_writes.lock() = fail;
        }

        fn get(&self, key: &str) -> Option<String> {
            self.values.lock().get(key).cloned()
        }

        fn write_count(&self) -> usize {
            *self.writes.lock()
        }
    }

    impl SystemProxyBackend for MockSettings {
        fn get_global(&self, key: &str) -> io::Result<Option<String>> {
            if *self.fail_reads.lock()
                || self
                    .fail_key
                    .lock()
                    .as_ref()
                    .is_some_and(|(k, op)| *k == key && *op == "get")
            {
                return Err(io::Error::other("settings read failed"));
            }
            Ok(self.values.lock().get(key).cloned())
        }

        fn put_global(&self, key: &str, value: &str) -> io::Result<()> {
            if *self.fail_writes.lock()
                || self
                    .fail_key
                    .lock()
                    .as_ref()
                    .is_some_and(|(k, op)| *k == key && *op == "put")
            {
                return Err(io::Error::other("settings write failed"));
            }
            *self.writes.lock() += 1;
            self.values.lock().insert(key.to_owned(), value.to_owned());
            if key == PROXY_KEYS[0] && *self.mirror_primary.lock() {
                let (host, port) = value.rsplit_once(':').unwrap();
                for (companion, mirrored) in PROXY_KEYS[1..].iter().zip([host, port, ""]) {
                    self.values
                        .lock()
                        .insert((*companion).into(), mirrored.into());
                }
            }
            Ok(())
        }

        fn delete_global(&self, key: &str) -> io::Result<()> {
            if *self.fail_writes.lock()
                || self
                    .fail_key
                    .lock()
                    .as_ref()
                    .is_some_and(|(k, op)| *k == key && *op == "delete")
            {
                return Err(io::Error::other("settings delete failed"));
            }
            *self.writes.lock() += 1;
            self.values.lock().remove(key);
            Ok(())
        }
    }

    #[test]
    fn tproxy_sweep_only_accepts_the_recorded_owner() {
        for listing in [
            "-N MZ_TPO_123_4",
            "-A OUTPUT -j MZ_TPE_123_0",
            "table ip meowz_tproxy4_123_2",
            "table ip6 meowz_tproxy6_probe_123_1",
        ] {
            assert!(check_tproxy_listing(listing, Some(123)).is_ok());
            assert!(check_tproxy_listing(listing, None).is_err());
            assert!(check_tproxy_listing(listing, Some(456)).is_err());
        }
        assert!(check_tproxy_listing("-N OTHER", None).is_ok());
    }

    #[test]
    fn output_chain_cleanup_requires_confirmed_absence() {
        let rules = "-N MZ_TUN_OUT4\n-A OUTPUT -j MZ_TUN_OUT4\n-A OUTPUT -j OTHER";
        for fail in ["-S", "-D", "-F", "-X"] {
            assert!(remove_output_chain("MZ_TUN_OUT4", |args| {
                assert!(!args.contains(&"OTHER"));
                if args.contains(&fail) {
                    return Err(io::Error::other("fault"));
                }
                Ok(rules.into())
            })
            .is_err());
        }
        assert!(remove_output_chain("MZ_TUN_OUT4", |_| Ok(rules.into())).is_err());
        let mut deleted = false;
        remove_output_chain("MZ_TUN_OUT4", |args| {
            if args.contains(&"-X") {
                deleted = true;
            }
            Ok(if deleted { "-A OUTPUT -j OTHER" } else { rules }.into())
        })
        .unwrap();
        assert!(deleted);
        remove_output_chain("MZ_TUN_OUT4", |args| {
            assert!(args.contains(&"-S"));
            Ok("-N OTHER".into())
        })
        .unwrap();
    }

    #[test]
    fn recovery_refuses_corrupt_ownership_and_dangling_links() {
        let dir = tempfile::tempdir().unwrap();
        let path = owned_state_path(dir.path());
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mock = MockSettings::new(&[]);
        for raw in [
            "{",
            r#"{"unknown":true}"#,
            "{}",
            r#"{"tun":{"routeTable":0,"routeRulePriority":12,"interceptMark":1048576}}"#,
            r#"{"systemProxy":{"appliedValue":"127.0.0.1:7890"}}"#,
        ] {
            std::fs::write(&path, raw).unwrap();
            assert!(mark_tun_owned(dir.path(), &DaemonConfig::default(), false).is_err());
            assert!(mark_tproxy_owned(dir.path(), &DaemonConfig::default(), false).is_err());
            assert!(
                SystemProxyGuard::enable_with_backend(path.clone(), 7890, mock.clone()).is_err()
            );
            assert_eq!(std::fs::read_to_string(&path).unwrap(), raw);
        }
        std::fs::remove_file(&path).unwrap();
        std::os::unix::fs::symlink(dir.path().join("missing"), &path).unwrap();
        assert!(load_owned_state(&path).is_err());
        assert_eq!(mock.write_count(), 0);
    }

    #[test]
    fn system_proxy_failed_initial_snapshots_never_write_or_overwrite_pending_recovery() {
        let dir = tempfile::tempdir().unwrap();
        let path = owned_state_path(dir.path());
        for key in PROXY_KEYS {
            let mock = MockSettings::new(&[("http_proxy", "previous:3128")]);
            *mock.fail_key.lock() = Some((key, "get"));
            assert!(
                SystemProxyGuard::enable_with_backend(path.clone(), 7890, mock.clone()).is_err()
            );
            assert_eq!(mock.write_count(), 0);
            assert!(!path.exists());
        }
    }

    #[test]
    fn restoring_primary_can_mirror_over_companions_including_external_edits() {
        for initial in [
            vec![],
            vec![(PROXY_KEYS[0], "old:8080"), (PROXY_KEYS[3], "lan")],
        ] {
            let dir = tempfile::tempdir().unwrap();
            let path = owned_state_path(dir.path());
            let mock = MockSettings::new(&initial);
            let mut expected = read_proxy(mock.as_ref()).unwrap();
            *mock.mirror_primary.lock() = true;
            let guard =
                SystemProxyGuard::enable_with_backend(path.clone(), 7890, mock.clone()).unwrap();
            std::mem::forget(guard);
            mock.put_global(PROXY_KEYS[1], "user-edit").unwrap();
            expected[1] = Some("user-edit".into());
            *mock.fail_key.lock() = Some((PROXY_KEYS[1], "put"));
            assert_eq!(
                restore_owned_system_proxy(&path, mock.as_ref()),
                RestoreOutcome::DeferredRetry
            );
            assert!(path.exists());
            *mock.fail_key.lock() = None;
            assert_eq!(
                restore_owned_system_proxy(&path, mock.as_ref()),
                RestoreOutcome::ExternalOverridePreserved
            );
            assert_eq!(read_proxy(mock.as_ref()).unwrap(), expected);
            assert!(!path.exists());
        }
    }

    #[test]
    fn every_proxy_key_retries_failed_restore_after_restart_and_preserves_external_values() {
        let dir = tempfile::tempdir().unwrap();
        let path = owned_state_path(dir.path());
        for (op, previous) in [
            (
                "put",
                vec![
                    (PROXY_KEYS[0], "previous:3128"),
                    (PROXY_KEYS[1], "previous"),
                    (PROXY_KEYS[2], "3128"),
                    (PROXY_KEYS[3], "lan"),
                ],
            ),
            ("delete", vec![]),
        ] {
            for key in PROXY_KEYS {
                let mock = MockSettings::new(&previous);
                let original = read_proxy(mock.as_ref()).unwrap();
                let guard = SystemProxyGuard::enable_with_backend(path.clone(), 7890, mock.clone())
                    .unwrap();
                std::mem::forget(guard);
                // Simulate asynchronous companion updates by SettingsProvider.
                for (k, v) in PROXY_KEYS[1..].iter().zip(["127.0.0.1", "7890", ""]) {
                    mock.put_global(k, v).unwrap();
                }
                *mock.fail_key.lock() = Some((key, op));
                assert_eq!(
                    restore_owned_system_proxy(&path, mock.as_ref()),
                    RestoreOutcome::DeferredRetry
                );
                let record = std::fs::read(&path).unwrap();
                assert!(
                    SystemProxyGuard::enable_with_backend(path.clone(), 8888, mock.clone())
                        .is_err()
                );
                assert_eq!(record, std::fs::read(&path).unwrap());
                *mock.fail_key.lock() = None;
                assert_eq!(
                    restore_owned_system_proxy(&path, mock.as_ref()),
                    RestoreOutcome::Restored
                );
                assert_eq!(read_proxy(mock.as_ref()).unwrap(), original);
                assert!(!path.exists());
            }
        }
        let mock = MockSettings::new(&[(PROXY_KEYS[1], "original")]);
        let mut guard =
            SystemProxyGuard::enable_with_backend(path.clone(), 7890, mock.clone()).unwrap();
        mock.put_global(PROXY_KEYS[1], "new-host").unwrap();
        guard.disable();
        assert_eq!(mock.get(PROXY_KEYS[1]).as_deref(), Some("new-host"));
    }

    #[test]
    fn system_proxy_retains_recovery_record_on_read_or_write_errors() {
        let dir = tempfile::tempdir().unwrap();
        let state_path = owned_state_path(dir.path());
        let cfg = DaemonConfig::default();

        // 1. Read failure keeps owned_network.json and retries cleanly once healthy.
        let read_fail = MockSettings::new(&[("http_proxy", "original:8080")]);
        let mut guard =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, read_fail.clone())
                .unwrap();
        assert_eq!(
            read_fail.get("http_proxy").as_deref(),
            Some("127.0.0.1:7890")
        );
        read_fail.set_fail_reads(true);
        guard.disable();
        assert!(guard.is_active());
        assert!(state_path.exists());
        assert_eq!(
            read_fail.get("http_proxy").as_deref(),
            Some("127.0.0.1:7890")
        );
        assert!(
            cleanup_owned_network_state_with_backend(dir.path(), &cfg, read_fail.as_ref()).is_err()
        );
        assert!(state_path.exists());

        read_fail.set_fail_reads(false);
        assert_eq!(
            restore_owned_system_proxy(&state_path, read_fail.as_ref()),
            RestoreOutcome::Restored
        );
        assert_eq!(
            read_fail.get("http_proxy").as_deref(),
            Some("original:8080")
        );
        assert!(!state_path.exists());
        // Disarm Drop on the original guard now that recovery completed.
        guard.disable();

        // 2. Write failure retains owned_network.json until a later restore succeeds.
        let write_fail = MockSettings::new(&[("http_proxy", "prev:3128")]);
        let mut guard2 =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, write_fail.clone())
                .unwrap();
        write_fail.set_fail_writes(true);
        guard2.disable();
        assert!(guard2.is_active());
        assert!(state_path.exists());
        assert_eq!(
            write_fail.get("http_proxy").as_deref(),
            Some("127.0.0.1:7890")
        );

        write_fail.set_fail_writes(false);
        guard2.disable();
        assert!(!guard2.is_active());
        assert_eq!(write_fail.get("http_proxy").as_deref(), Some("prev:3128"));
        assert!(!state_path.exists());

        // 3. Read failure followed by user manual change preserves user's new proxy on retry.
        let user_changed = MockSettings::new(&[("http_proxy", "old:1080")]);
        let mut guard3 =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, user_changed.clone())
                .unwrap();
        user_changed.set_fail_reads(true);
        guard3.disable();
        assert!(state_path.exists());
        user_changed
            .put_global("http_proxy", "user-new:8888")
            .unwrap();
        user_changed.set_fail_reads(false);
        assert_eq!(
            restore_owned_system_proxy(&state_path, user_changed.as_ref()),
            RestoreOutcome::ExternalOverridePreserved
        );
        assert_eq!(
            user_changed.get("http_proxy").as_deref(),
            Some("user-new:8888")
        );
        assert!(!state_path.exists());
        guard3.disable();
    }

    #[test]
    fn owned_system_proxy_never_clobbers_external_config_and_restores_previous() {
        let dir = tempfile::tempdir().unwrap();
        let state_path = owned_state_path(dir.path());

        // 1. Cold start with external proxy and no owned state: strict no-op.
        let mock = MockSettings::new(&[("http_proxy", "192.168.1.10:8888")]);
        restore_owned_system_proxy(&state_path, mock.as_ref());
        assert_eq!(mock.get("http_proxy").as_deref(), Some("192.168.1.10:8888"));
        assert_eq!(mock.write_count(), 0);

        // 2. Enable + disable restores the previous external proxy.
        let mut guard =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, mock.clone()).unwrap();
        assert_eq!(mock.get("http_proxy").as_deref(), Some("127.0.0.1:7890"));
        assert!(state_path.exists());
        guard.disable();
        assert_eq!(mock.get("http_proxy").as_deref(), Some("192.168.1.10:8888"));
        assert!(!state_path.exists());

        // 3. Enable + disable clears when previously empty.
        let empty = MockSettings::new(&[]);
        let mut guard2 =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, empty.clone()).unwrap();
        assert_eq!(empty.get("http_proxy").as_deref(), Some("127.0.0.1:7890"));
        guard2.disable();
        assert_eq!(empty.get("http_proxy"), None);
        assert!(!state_path.exists());

        // 4. External overwrite after enable is preserved on disable.
        let overwritten = MockSettings::new(&[("http_proxy", "10.0.0.2:3128")]);
        let mut guard3 =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, overwritten.clone())
                .unwrap();
        overwritten
            .put_global("http_proxy", "10.9.9.9:8080")
            .unwrap();
        guard3.disable();
        assert_eq!(
            overwritten.get("http_proxy").as_deref(),
            Some("10.9.9.9:8080")
        );
        assert!(!state_path.exists());

        // 5. Crash recovery restores owned state and removes owned_network.json.
        let crash = MockSettings::new(&[("http_proxy", "172.16.0.5:8080")]);
        let guard4 =
            SystemProxyGuard::enable_with_backend(state_path.clone(), 7890, crash.clone()).unwrap();
        std::mem::forget(guard4);
        assert!(state_path.exists());
        restore_owned_system_proxy(&state_path, crash.as_ref());
        assert_eq!(crash.get("http_proxy").as_deref(), Some("172.16.0.5:8080"));
        assert!(!state_path.exists());
    }

    #[test]
    fn default_settings_disable_start_on_boot_and_include_overlay_ifaces() {
        let dir = tempfile::tempdir().unwrap();
        let store = crate::storage::Store::open(dir.path()).unwrap();
        let settings = store.load_settings().unwrap().settings;
        assert!(!settings.start_on_boot);
        let cfg = DaemonConfig::default();
        for pat in ["rt*", "zt*", "tun*", "wg*", "lxc*", "veth*", "br*"] {
            assert!(
                cfg.bypass_ifaces.iter().any(|i| i == pat),
                "missing default bypass pattern {pat}"
            );
        }
    }

    #[test]
    fn route_bypass_filter_includes_rt_and_lxc_but_skips_netd_uplink_tables() {
        let zt_idx = 11u32;
        let lxc_idx = 12u32;
        let wlan_idx = 21u32;
        let rmnet_idx = 22u32;
        let bypass_indices: HashSet<u32> = [zt_idx, lxc_idx].into_iter().collect();
        let exclude_table = 251u32;

        assert!(should_include_route_in_bypass(
            250,
            Some(zt_idx),
            &bypass_indices,
            exclude_table
        ));
        assert!(should_include_route_in_bypass(
            254,
            Some(lxc_idx),
            &bypass_indices,
            exclude_table
        ));
        assert!(should_include_route_in_bypass(
            250,
            None,
            &bypass_indices,
            exclude_table
        ));
        assert!(!should_include_route_in_bypass(
            1021,
            Some(rmnet_idx),
            &bypass_indices,
            exclude_table
        ));
        assert!(!should_include_route_in_bypass(
            1020,
            Some(wlan_idx),
            &bypass_indices,
            exclude_table
        ));
        assert!(!should_include_route_in_bypass(
            1021,
            None,
            &bypass_indices,
            exclude_table
        ));
        assert!(!should_include_route_in_bypass(
            251,
            None,
            &bypass_indices,
            exclude_table
        ));
    }

    #[test]
    fn classify_interface_name_handles_wifi_cellular_ethernet_and_other() {
        let dir = tempfile::tempdir().unwrap();
        let wifi_custom = dir.path().join("custom_wifi");
        std::fs::create_dir_all(wifi_custom.join("wireless")).unwrap();
        let wlan_uevent = dir.path().join("u0");
        std::fs::create_dir_all(&wlan_uevent).unwrap();
        std::fs::write(wlan_uevent.join("uevent"), "DEVTYPE=wlan\n").unwrap();
        let wwan_uevent = dir.path().join("c0");
        std::fs::create_dir_all(&wwan_uevent).unwrap();
        std::fs::write(wwan_uevent.join("uevent"), "DEVTYPE=wwan\n").unwrap();

        assert_eq!(
            classify_interface_name("custom_wifi", dir.path()),
            ActiveNetworkKind::Wifi
        );
        assert_eq!(
            classify_interface_name("u0", dir.path()),
            ActiveNetworkKind::Wifi
        );
        assert_eq!(
            classify_interface_name("wlan0", dir.path()),
            ActiveNetworkKind::Wifi
        );
        assert_eq!(
            classify_interface_name("c0", dir.path()),
            ActiveNetworkKind::Cellular
        );
        assert_eq!(
            classify_interface_name("rmnet_data0", dir.path()),
            ActiveNetworkKind::Cellular
        );
        assert_eq!(
            classify_interface_name("ccmni1", dir.path()),
            ActiveNetworkKind::Cellular
        );
        assert_eq!(
            classify_interface_name("eth0", dir.path()),
            ActiveNetworkKind::Ethernet
        );
        assert_eq!(
            classify_interface_name("usb0", dir.path()),
            ActiveNetworkKind::Ethernet
        );
        assert_eq!(
            classify_interface_name("rndis0", dir.path()),
            ActiveNetworkKind::Ethernet
        );
        assert_eq!(
            classify_interface_name("tun0", dir.path()),
            ActiveNetworkKind::Other
        );
        assert_eq!(ActiveNetworkKind::Wifi.ledger_label(), "Wi-Fi");
        assert_eq!(ActiveNetworkKind::Ethernet.ledger_label(), "Ethernet");
        assert_eq!(ActiveNetworkKind::Cellular.ledger_label(), "Cellular");
        assert_eq!(ActiveNetworkKind::Other.ledger_label(), "Other");
    }

    #[test]
    fn local_date_and_time_zone_detection_behave_consistently() {
        let plus_8 = meowz_common::traffic_ledger::TimeZone {
            offset: 8 * 3600,
            next: None,
        };
        // 2026-12-31T15:59:59Z -> 2026-12-31 23:59:59+08:00
        let before = 1_798_732_799;
        // 2026-12-31T16:00:01Z -> 2027-01-01 00:00:01+08:00
        let after = 1_798_732_801;
        assert_eq!(
            local_date_for_unix(before, plus_8).to_string(),
            "2026-12-31"
        );
        assert_eq!(local_date_for_unix(after, plus_8).to_string(), "2027-01-01");

        let tz = detect_local_time_zone();
        assert!(
            (-12 * 3600..=14 * 3600).contains(&tz.offset),
            "unexpected local offset: {:?}",
            tz
        );
    }
}
