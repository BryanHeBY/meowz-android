//! Android & Linux root data-plane helpers:
//! - High-bit `SO_MARK` protector preserving Android `netd` low 20 bits
//! - `NETLINK_SOCK_DIAG` + `/proc/net/*` socket owner lookup + `/data/system/packages.list`
//! - `DirectBypassPredicate` and `UidFilter` builders for per-app split routing
//! - `TproxyFirewallPlan` builder & backend preference mapping
//! - Root `/dev/tun` (`TUNSETIFF` `IFF_TUN | IFF_NO_PI`) device + rtnetlink/mangle guard
//! - Android `settings global http_proxy` guard for `system_proxy` mode
//! - Crash-recovery & uninstall cleanup across TPROXY, TUN, and system proxy

use std::collections::{HashMap, HashSet};
use std::fs::Metadata;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6};
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::process::Command;
use std::sync::Arc;
use std::time::Instant;

use async_trait::async_trait;
use ipnet::{Ipv4Net, Ipv6Net};
use meowz_common::{Network, ProcessInfo};
use meowz_listener::tproxy::{
    FirewallBackend, FirewallBackendPreference, L4Proto, SocketProtectFn, TproxyCapabilities,
    TproxyFirewall, TproxyFirewallPlan, UidFilter,
};
use meowz_tunnel::{ConnectionOwnerLookup, DirectBypassPredicate};
use parking_lot::Mutex;
#[cfg(not(target_os = "android"))]
use tracing::debug;
#[cfg(target_os = "android")]
use tracing::info;
use tracing::warn;

use crate::config_patch::{EffectiveRuntimeFlags, TunAddressPlan};
use crate::protocol::{KsuCapabilitiesDto, KsuPerAppDto};
use crate::storage::DaemonConfig;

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
    last_check: Option<Instant>,
}

pub struct PackageUidCache {
    path: std::path::PathBuf,
    inner: Mutex<PackagesSnapshot>,
}

impl PackageUidCache {
    pub fn android_default() -> Self {
        Self::new(PACKAGES_LIST_PATH)
    }

    pub fn new(path: impl Into<std::path::PathBuf>) -> Self {
        Self {
            path: path.into(),
            inner: Mutex::new(PackagesSnapshot::default()),
        }
    }

    fn refresh_if_needed(&self, snap: &mut PackagesSnapshot) {
        if snap
            .last_check
            .is_some_and(|t| t.elapsed() < std::time::Duration::from_secs(2))
        {
            return;
        }
        snap.last_check = Some(Instant::now());
        let Ok(meta) = std::fs::metadata(&self.path) else {
            return;
        };
        let stamp = file_stamp(&meta);
        if snap.stamp == Some(stamp) {
            return;
        }
        let Ok(contents) = std::fs::read_to_string(&self.path) else {
            return;
        };
        let (pkg_to_uid, uid_to_pkg) = parse_packages_list(&contents);
        snap.stamp = Some(stamp);
        snap.pkg_to_uid = pkg_to_uid;
        snap.uid_to_pkg = uid_to_pkg;
    }

    pub fn uid_for_package(&self, package: &str) -> Option<u32> {
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap);
        snap.pkg_to_uid.get(package).copied()
    }

    pub fn package_for_uid(&self, uid: u32) -> Option<String> {
        let app_id = uid % 100_000;
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap);
        snap.uid_to_pkg.get(&app_id).cloned()
    }

    pub fn resolve_packages(&self, packages: &[String]) -> HashSet<u32> {
        let mut snap = self.inner.lock();
        self.refresh_if_needed(&mut snap);
        packages
            .iter()
            .filter_map(|pkg| snap.pkg_to_uid.get(pkg).copied())
            .collect()
    }
}

fn file_stamp(meta: &Metadata) -> (u64, u64, i64, i64) {
    (meta.ino(), meta.len(), meta.mtime(), meta.mtime_nsec())
}

pub fn parse_packages_list(contents: &str) -> (HashMap<String, u32>, HashMap<u32, String>) {
    let mut pkg_to_uid = HashMap::new();
    let mut uid_to_pkg = HashMap::new();
    for line in contents.lines() {
        let mut parts = line.split_whitespace();
        let (Some(pkg), Some(uid_str)) = (parts.next(), parts.next()) else {
            continue;
        };
        let Ok(uid) = uid_str.parse::<u32>() else {
            continue;
        };
        let app_id = uid % 100_000;
        pkg_to_uid.insert(pkg.to_owned(), app_id);
        uid_to_pkg.entry(app_id).or_insert_with(|| pkg.to_owned());
    }
    (pkg_to_uid, uid_to_pkg)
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
) -> (UidFilter, Option<DirectBypassPredicate>) {
    if per_app.packages.is_empty() {
        return (UidFilter::All, None);
    }
    let resolved_uids: Arc<HashSet<u32>> = Arc::new(packages.resolve_packages(&per_app.packages));
    let pkg_set: Arc<HashSet<String>> = Arc::new(per_app.packages.iter().cloned().collect());
    let mut sorted: Vec<u32> = resolved_uids.iter().copied().collect();
    sorted.sort_unstable();
    let ranges: Vec<(u32, u32)> = sorted.into_iter().map(|u| (u, u)).collect();

    if per_app.mode.eq_ignore_ascii_case("bypass") {
        let uids = Arc::clone(&resolved_uids);
        let pkgs = Arc::clone(&pkg_set);
        let predicate: DirectBypassPredicate = Arc::new(move |meta| {
            if let Some(uid) = meta.uid {
                if uids.contains(&(uid % 100_000)) {
                    return true;
                }
            }
            !meta.process.is_empty() && pkgs.contains(meta.process.as_str())
        });
        (UidFilter::Exclude(ranges), Some(predicate))
    } else {
        let uids = Arc::clone(&resolved_uids);
        let pkgs = Arc::clone(&pkg_set);
        let predicate: DirectBypassPredicate = Arc::new(move |meta| {
            if let Some(uid) = meta.uid {
                return !uids.contains(&(uid % 100_000));
            }
            if !meta.process.is_empty() {
                return !pkgs.contains(meta.process.as_str());
            }
            false
        });
        (UidFilter::Allow(ranges), Some(predicate))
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

pub fn build_tproxy_firewall_plan(
    cfg: &DaemonConfig,
    tproxy_port: u16,
    use_v6: bool,
    flags: &EffectiveRuntimeFlags,
    uid_filter: UidFilter,
) -> TproxyFirewallPlan {
    let block_ports = if flags.dns_hijacking {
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
        dns_hijack: flags.dns_hijacking,
        block_ports,
        fake_ip_v4: flags.fake_ip_v4,
        fake_ip_v6: flags.fake_ip_v6,
        bypass_ifaces: cfg.bypass_ifaces.clone(),
        bypass_cidrs_v4: default_bypass_cidrs_v4(),
        bypass_cidrs_v6: default_bypass_cidrs_v6(),
        uid_filter,
        include_root: false,
        lan_ifaces: Vec::new(),
    }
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
            ifr_flags: IFF_TUN | IFF_NO_PI,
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
mod tun_routing {
    use super::*;
    use netlink_packet_core::{
        NetlinkHeader, NetlinkMessage, NetlinkPayload, NLM_F_ACK, NLM_F_CREATE, NLM_F_EXCL,
        NLM_F_REPLACE, NLM_F_REQUEST,
    };
    use netlink_packet_route::address::{AddressAttribute, AddressMessage};
    use netlink_packet_route::link::{LinkAttribute, LinkFlags, LinkMessage};
    use netlink_packet_route::route::{
        RouteAttribute, RouteMessage, RouteProtocol, RouteScope, RouteType,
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

    pub struct KernelTunGuard {
        route_table: u32,
        route_rule_priority: u32,
        intercept_mark: u32,
        use_v6: bool,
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
                let _ = nl.request(
                    RouteNetlinkMessage::NewRoute(route6),
                    NLM_F_ACK | NLM_F_CREATE | NLM_F_REPLACE,
                );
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
                let _ = nl.request(
                    RouteNetlinkMessage::NewRule(rule6),
                    NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL,
                );
            }
            guard.rules_installed = true;

            // 5. OUTPUT mangle mark rules directing selected app traffic into mz0.
            if let Err(err) = install_tun_iptables_rules(false, cfg, flags, uid_filter) {
                let _ = guard.teardown();
                return Err(err);
            }
            if use_v6 {
                if let Err(err) = install_tun_iptables_rules(true, cfg, flags, uid_filter) {
                    warn!("IPv6 Kernel TUN OUTPUT mark rules unavailable: {err}");
                }
            }
            Ok(guard)
        }

        pub fn teardown(&mut self) -> io::Result<()> {
            if self.torn_down {
                return Ok(());
            }
            self.torn_down = true;
            remove_tun_iptables_rules(false);
            remove_tun_iptables_rules(true);
            if let Ok(mut nl) = Netlink::open() {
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
                        let _ = nl.request(RouteNetlinkMessage::DelRule(rule), NLM_F_ACK);
                    }
                }
                if self.routes_installed {
                    if let Ok(idx) = ifindex(TUN_DEV_NAME) {
                        for v6 in [false, true] {
                            let route = build_default_route(v6, self.route_table, idx);
                            let _ = nl.request(RouteNetlinkMessage::DelRoute(route), NLM_F_ACK);
                        }
                    }
                }
            }
            Ok(())
        }
    }

    impl Drop for KernelTunGuard {
        fn drop(&mut self) {
            let _ = self.teardown();
        }
    }

    pub fn cleanup_stale_tun_rules(table: u32, prio: u32, intercept_mark: u32) {
        remove_tun_iptables_rules(false);
        remove_tun_iptables_rules(true);
        if let Ok(mut nl) = Netlink::open() {
            for v6 in [false, true] {
                let rule = build_rule(v6, prio, intercept_mark, table);
                for _ in 0..8 {
                    if nl
                        .request(RouteNetlinkMessage::DelRule(rule.clone()), NLM_F_ACK)
                        .is_err()
                    {
                        break;
                    }
                }
                let mut route = RouteMessage::default();
                route.header.address_family = if v6 {
                    AddressFamily::Inet6
                } else {
                    AddressFamily::Inet
                };
                route.header.protocol = RouteProtocol::Static;
                route.header.scope = RouteScope::Universe;
                route.header.kind = RouteType::Unicast;
                route.attributes.push(RouteAttribute::Table(table));
                let _ = nl.request(RouteNetlinkMessage::DelRoute(route), NLM_F_ACK);
            }
        }
    }

    fn install_tun_iptables_rules(
        v6: bool,
        cfg: &DaemonConfig,
        flags: &EffectiveRuntimeFlags,
        uid_filter: &UidFilter,
    ) -> io::Result<()> {
        let cmd = if v6 { "ip6tables" } else { "iptables" };
        let restore_cmd = if v6 {
            "ip6tables-restore"
        } else {
            "iptables-restore"
        };
        let chain = if v6 { TUN_CHAIN_V6 } else { TUN_CHAIN_V4 };
        let mut script = format!("*mangle\n:{chain} - [0:0]\n-F {chain}\n");
        let bmark = cfg.bypass_mark;
        let imark = cfg.intercept_mark;
        script.push_str(&format!(
            "-A {chain} -m mark --mark 0x{bmark:x}/0x{bmark:x} -j RETURN\n"
        ));
        script.push_str(&format!("-A {chain} -o {TUN_DEV_NAME} -j RETURN\n"));
        for iface in &cfg.bypass_ifaces {
            if iface == "lo" {
                continue;
            }
            let normalized = iface.replace('*', "+");
            script.push_str(&format!("-A {chain} -o {normalized} -j RETURN\n"));
        }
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
        script.push_str(&format!("-A {chain} -o lo -j RETURN\n"));
        if v6 {
            for cidr in default_bypass_cidrs_v6() {
                script.push_str(&format!("-A {chain} -d {cidr} -j RETURN\n"));
            }
        } else {
            for cidr in default_bypass_cidrs_v4() {
                script.push_str(&format!("-A {chain} -d {cidr} -j RETURN\n"));
            }
        }
        if flags.dns_hijacking {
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
        run_iptables_restore(restore_cmd, &script)?;
        let _ = run_cmd_android_fallback(cmd, &["-t", "mangle", "-C", "OUTPUT", "-j", chain])
            .or_else(|_| {
                run_cmd_android_fallback(cmd, &["-t", "mangle", "-A", "OUTPUT", "-j", chain])
            });
        Ok(())
    }

    fn remove_tun_iptables_rules(v6: bool) {
        let cmd = if v6 { "ip6tables" } else { "iptables" };
        let chain = if v6 { TUN_CHAIN_V6 } else { TUN_CHAIN_V4 };
        for _ in 0..8 {
            if run_cmd_android_fallback(cmd, &["-t", "mangle", "-D", "OUTPUT", "-j", chain])
                .is_err()
            {
                break;
            }
        }
        let _ = run_cmd_android_fallback(cmd, &["-t", "mangle", "-F", chain]);
        let _ = run_cmd_android_fallback(cmd, &["-t", "mangle", "-X", chain]);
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
pub fn cleanup_stale_tun_rules(_table: u32, _prio: u32, _intercept_mark: u32) {}

// -----------------------------------------------------------------------------
// System proxy guard (Android `settings put global http_proxy`)
// -----------------------------------------------------------------------------

pub struct SystemProxyGuard {
    active: bool,
}

impl SystemProxyGuard {
    pub fn enable(mixed_port: u16) -> io::Result<Self> {
        #[cfg(target_os = "android")]
        {
            let value = format!("127.0.0.1:{mixed_port}");
            run_cmd_android_fallback("settings", &["put", "global", "http_proxy", &value])?;
            info!("Android global http_proxy set to {value}");
            Ok(Self { active: true })
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = mixed_port;
            debug!("SystemProxyGuard::enable is a no-op outside Android");
            Ok(Self { active: false })
        }
    }

    pub fn is_active(&self) -> bool {
        self.active
    }

    pub fn disable(&mut self) {
        if !self.active {
            return;
        }
        self.active = false;
        clear_android_system_proxy();
    }
}

impl Drop for SystemProxyGuard {
    fn drop(&mut self) {
        self.disable();
    }
}

pub fn clear_android_system_proxy() {
    #[cfg(target_os = "android")]
    {
        let _ = run_cmd_android_fallback("settings", &["put", "global", "http_proxy", ":0"]);
        let _ = run_cmd_android_fallback("settings", &["delete", "global", "http_proxy"]);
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

/// Remove any leftover TPROXY, Kernel TUN, or system proxy state from crashes or uninstall.
pub fn cleanup_all_network_state(cfg: &DaemonConfig) {
    if let Err(err) = TproxyFirewall::cleanup_stale(
        cfg.route_table,
        cfg.route_rule_priority,
        (cfg.intercept_mark, cfg.intercept_mark),
    ) {
        warn!("stale TPROXY cleanup returned warning: {err}");
    }
    cleanup_stale_tun_rules(cfg.route_table, cfg.route_rule_priority, cfg.intercept_mark);
    clear_android_system_proxy();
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
        );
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
        );
        assert_eq!(filter_excl, UidFilter::Exclude(vec![(10456, 10456)]));
        let pred = pred_excl.unwrap();
        meta.uid = Some(110456);
        assert!(pred(&meta));
        meta.uid = Some(10123);
        assert!(!pred(&meta));
    }
}
