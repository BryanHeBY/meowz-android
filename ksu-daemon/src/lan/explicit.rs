//! External HTTP proxy listeners are bound to both the exact address and
//! kernel device. Never expose the local mixed listener's SOCKS UDP relay.
use super::discovery::Interface;
use ipnet::IpNet;
use meowz_common::{AuthConfig, LanAcl};
use meowz_tunnel::Tunnel;
use socket2::{Domain, Protocol, Socket, Type};
use std::{
    io,
    net::{IpAddr, SocketAddr},
    sync::Arc,
};
use tokio::{net::TcpListener, task::JoinSet};

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Binding {
    pub name: String,
    pub index: u32,
    pub address: IpAddr,
    pub port: u16,
    pub sources: Vec<IpNet>,
}

impl Binding {
    pub fn selected(link: &Interface, address: IpAddr, port: u16, sources: &[IpNet]) -> Self {
        Self {
            name: link.name.clone(),
            index: link.index,
            address,
            port,
            sources: sources
                .iter()
                .copied()
                .filter(|net| net.addr().is_ipv4() == address.is_ipv4())
                .collect(),
        }
    }

    fn allows(&self, ip: IpAddr) -> bool {
        !ip.is_unspecified()
            && !ip.is_multicast()
            && !ip.is_loopback()
            && self.sources.iter().any(|net| net.contains(&ip))
    }

    #[cfg(any(target_os = "android", target_os = "linux"))]
    fn bind(&self) -> io::Result<TcpListener> {
        use std::ffi::CString;
        use std::os::fd::AsRawFd;
        let device = CString::new(self.name.as_str())?;
        let check_index = || {
            // SAFETY: CString supplies a valid, live NUL-terminated name.
            if self.index != 0 && unsafe { libc::if_nametoindex(device.as_ptr()) } == self.index {
                Ok(())
            } else {
                Err(io::Error::from(io::ErrorKind::AddrNotAvailable))
            }
        };
        check_index()?;
        if self.address.is_unspecified()
            || self.address.is_loopback()
            || self.address.is_multicast()
            || self.sources.is_empty()
        {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let addr = SocketAddr::new(self.address, self.port);
        let sock = Socket::new(Domain::for_address(addr), Type::STREAM, Some(Protocol::TCP))?;
        if addr.is_ipv6() {
            sock.set_only_v6(true)?;
        }
        // SAFETY: fd is exclusively owned and name includes the terminating NUL.
        if unsafe {
            libc::setsockopt(
                sock.as_raw_fd(),
                libc::SOL_SOCKET,
                libc::SO_BINDTODEVICE,
                device.as_ptr().cast(),
                device.as_bytes_with_nul().len() as libc::socklen_t,
            )
        } != 0
        {
            return Err(io::Error::last_os_error());
        }
        sock.set_reuse_address(true)?;
        sock.set_nonblocking(true)?;
        sock.bind(&addr.into())?;
        check_index()?;
        sock.listen(128)?;
        TcpListener::from_std(sock.into())
    }

    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    fn bind(&self) -> io::Result<TcpListener> {
        Err(io::ErrorKind::Unsupported.into())
    }
}

#[derive(Clone)]
pub(super) struct Context {
    pub auth: Arc<AuthConfig>,
    pub acl: Arc<LanAcl>,
    pub tunnel: Tunnel,
}

pub(super) struct Listener {
    pub spec: Binding,
    task: tokio::task::JoinHandle<()>,
}

impl Listener {
    pub fn alive(&self) -> bool {
        !self.task.is_finished()
    }
    pub fn install(spec: Binding, ctx: Context) -> io::Result<Self> {
        let socket = spec.bind()?;
        let task = tokio::spawn(serve(socket, spec.clone(), ctx));
        Ok(Self { spec, task })
    }
    pub async fn retire(mut self) {
        self.task.abort();
        let _ = (&mut self.task).await;
    }
}
impl Drop for Listener {
    fn drop(&mut self) {
        self.task.abort();
    }
}

async fn serve(listener: TcpListener, spec: Binding, ctx: Context) {
    // Dropping this generation also aborts accepted connections. No detached
    // per-client relay can outlive a stop, IP change or narrower ACL.
    let mut children = JoinSet::new();
    loop {
        tokio::select! {
            Some(_) = children.join_next(), if !children.is_empty()=>{},
            result = listener.accept(), if children.len()<256=>{
                let Ok((stream,peer))=result else {break};
                if !spec.allows(peer.ip()) || !ctx.acl.allows(peer.ip()) { continue; }
                let ctx=ctx.clone();
                let port=spec.port;
                children.spawn(async move {
                    meowz_listener::http_proxy::handle_http(&ctx.tunnel,stream,peer,None,Some(&ctx.auth),"ksu-lan-http",port,None).await;
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn selected_family_and_actual_peer_are_both_required() {
        let link = Interface {
            name: "lxcbr0".into(),
            index: 72,
            kind: "lxc".into(),
            addresses: vec![],
        };
        let sources = [
            "10.10.4.0/24".parse().unwrap(),
            "fd00:4::/64".parse().unwrap(),
        ];
        for (address, peer, other) in [
            ("10.10.4.1", "10.10.4.2", "fd00:4::2"),
            ("fd00:4::1", "fd00:4::2", "10.10.4.2"),
        ] {
            let s = Binding::selected(&link, address.parse().unwrap(), 7890, &sources);
            assert!(s.allows(peer.parse().unwrap()));
            for ip in [other, "10.10.5.2", "127.0.0.1", "::", "::1"] {
                assert!(!s.allows(ip.parse().unwrap()));
            }
        }
    }
}
