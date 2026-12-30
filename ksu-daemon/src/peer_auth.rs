//! Unix domain socket listener enforcing `SO_PEERCRED` (and optional Android
//! `SO_PEERSEC`) before handing any stream to Axum/Hyper, plus the
//! `allow_app_manage = false` read-only guard.

use std::collections::HashSet;
use std::fs;
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{FileTypeExt, MetadataExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;

use axum::extract::connect_info::Connected;
use axum::extract::{ConnectInfo, Request, State};
use axum::http::{Method, StatusCode};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use axum::serve::{IncomingStream, Listener};
use axum::Json;
use parking_lot::RwLock;
use tokio::net::{UnixListener, UnixStream};
use tracing::{debug, warn};

use crate::android_net::PackageUidCache;
use crate::protocol::KsuErrorBody;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PeerRole {
    Root,
    App,
}

#[derive(Debug, Clone)]
pub struct PeerIdentity {
    pub uid: u32,
    pub gid: u32,
    pub pid: Option<i32>,
    pub role: PeerRole,
    pub selinux_context: Option<String>,
}

#[derive(Clone)]
pub struct PeerAuthConfig {
    pub allow_app_manage: bool,
    pub enforce_selinux: bool,
    pub allowed_packages: Arc<Vec<String>>,
    pub allowed_uids: Arc<RwLock<HashSet<u32>>>,
    /// When set (primarily in host unit/integration tests), grants `PeerRole::Root`
    /// to this extra non-zero UID (for example the unprivileged test runner UID).
    pub extra_root_uids: Arc<HashSet<u32>>,
    pub package_cache: Arc<PackageUidCache>,
}

impl PeerAuthConfig {
    pub fn authorize(
        &self,
        uid: u32,
        gid: u32,
        pid: Option<i32>,
        ctx: Option<&str>,
    ) -> Option<PeerIdentity> {
        let role = if uid == 0 || self.extra_root_uids.contains(&uid) {
            if uid == 0 && self.enforce_selinux && !is_allowed_root_selinux(ctx) {
                warn!(
                    uid,
                    ?pid,
                    ?ctx,
                    "rejecting root peer with disallowed SELinux context"
                );
                return None;
            }
            PeerRole::Root
        } else if self.is_allowed_app_uid(uid) {
            if self.enforce_selinux && !is_allowed_app_selinux(ctx) {
                warn!(
                    uid,
                    ?pid,
                    ?ctx,
                    "rejecting app peer with disallowed SELinux context"
                );
                return None;
            }
            PeerRole::App
        } else {
            warn!(uid, ?pid, ?ctx, "rejecting unauthorized Unix socket peer");
            return None;
        };
        Some(PeerIdentity {
            uid,
            gid,
            pid,
            role,
            selinux_context: ctx.map(str::to_owned),
        })
    }

    fn is_allowed_app_uid(&self, uid: u32) -> bool {
        if self.allowed_uids.read().contains(&uid) {
            return true;
        }
        let app_id = uid % 100_000;
        self.allowed_packages
            .iter()
            .any(|pkg| self.package_cache.uid_for_package(pkg) == Some(app_id))
    }

    pub fn primary_app_uid(&self) -> Option<u32> {
        if let Some(&uid) = self.allowed_uids.read().iter().min() {
            return Some(uid);
        }
        self.allowed_packages
            .iter()
            .find_map(|pkg| self.package_cache.uid_for_package(pkg))
    }
}

/// Checks `u:r:(ksu|su|magisk):s0` (with optional MLS categories).
pub fn is_allowed_root_selinux(ctx: Option<&str>) -> bool {
    let Some(ctx) = ctx else { return false };
    let mut parts = ctx.split(':');
    let user = parts.next();
    let role = parts.next();
    let ty = parts.next();
    matches!(
        (user, role, ty),
        (Some("u"), Some("r"), Some("ksu" | "su" | "magisk"))
    )
}

/// Checks `u:r:untrusted_app(_all|_\d+)?:s0` (with optional MLS categories).
pub fn is_allowed_app_selinux(ctx: Option<&str>) -> bool {
    let Some(ctx) = ctx else { return false };
    let mut parts = ctx.split(':');
    let (Some("u"), Some("r"), Some(ty)) = (parts.next(), parts.next(), parts.next()) else {
        return false;
    };
    if ty == "untrusted_app" || ty == "untrusted_app_all" {
        return true;
    }
    ty.strip_prefix("untrusted_app_")
        .is_some_and(|suffix| !suffix.is_empty() && suffix.bytes().all(|b| b.is_ascii_digit()))
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn read_peer_selinux(stream: &UnixStream) -> Option<String> {
    let fd = stream.as_raw_fd();
    let mut buf = [0u8; 256];
    let mut len: libc::socklen_t = buf.len() as libc::socklen_t;
    // SAFETY: valid open socket fd and writable stack buffer of length `len`.
    let rc = unsafe {
        libc::getsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_PEERSEC,
            buf.as_mut_ptr().cast(),
            &mut len,
        )
    };
    if rc != 0 || len == 0 {
        return None;
    }
    let slice = &buf[..usize::min(len as usize, buf.len())];
    let trimmed = slice.split(|&b| b == 0).next().unwrap_or(slice);
    std::str::from_utf8(trimmed)
        .ok()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn read_peer_selinux(_stream: &UnixStream) -> Option<String> {
    None
}

pub struct PeerAuthUnixListener {
    inner: UnixListener,
    auth: PeerAuthConfig,
}

/// The directory entry has its own inode, distinct from the listener fd.
/// Keep it pinned across the stale-socket probe or graceful shutdown so an
/// unlinked inode cannot be recycled for a different daemon's socket.
pub struct ControlSocketOwner {
    path: PathBuf,
    #[cfg(any(target_os = "android", target_os = "linux"))]
    _pin: fs::File,
    dev: u64,
    ino: u64,
}

impl ControlSocketOwner {
    pub(crate) fn capture(path: &Path) -> io::Result<Self> {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        let pin = {
            use std::os::unix::fs::OpenOptionsExt;
            fs::OpenOptions::new()
                .read(true)
                .custom_flags(libc::O_PATH | libc::O_NOFOLLOW)
                .open(path)?
        };
        #[cfg(any(target_os = "android", target_os = "linux"))]
        let meta = pin.metadata()?;
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        let meta = fs::symlink_metadata(path)?;
        if !meta.file_type().is_socket() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "refusing non-socket path",
            ));
        }
        Ok(Self {
            path: path.to_owned(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            _pin: pin,
            dev: meta.dev(),
            ino: meta.ino(),
        })
    }

    /// The daemon lease serializes normal writers in the root-owned socket
    /// directory. Recheck the entry after waiting, even if the path is unchanged.
    pub fn remove_if_current(self) -> io::Result<()> {
        let current = match fs::symlink_metadata(&self.path) {
            Ok(m) => m,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(e),
        };
        if current.file_type().is_socket() && current.dev() == self.dev && current.ino() == self.ino
        {
            fs::remove_file(&self.path)?;
        }
        Ok(())
    }
}

impl PeerAuthUnixListener {
    pub fn bind(path: &Path, auth: PeerAuthConfig) -> io::Result<Self> {
        Self::bind_with_owner(path, auth).map(|(listener, _)| listener)
    }

    pub fn bind_with_owner(
        path: &Path,
        auth: PeerAuthConfig,
    ) -> io::Result<(Self, ControlSocketOwner)> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        match ControlSocketOwner::capture(path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
            Ok(previous) => match std::os::unix::net::UnixStream::connect(path) {
                Err(e) if e.kind() == io::ErrorKind::ConnectionRefused => {
                    previous.remove_if_current()?
                }
                Err(e) => return Err(e),
                Ok(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::AddrInUse,
                        "daemon socket is live",
                    ))
                }
            },
        }
        let inner = UnixListener::bind(path)?;
        let owner = ControlSocketOwner::capture(path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let app_uid = auth.primary_app_uid();
            if let Some(parent) = path.parent() {
                if !parent.as_os_str().is_empty() {
                    if let Some(uid) = app_uid {
                        chown_path(parent, 0, uid);
                        let _ = std::fs::set_permissions(
                            parent,
                            std::fs::Permissions::from_mode(0o750),
                        );
                    }
                }
            }
            if let Some(uid) = app_uid {
                chown_path(path, 0, uid);
                let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o660));
            } else {
                let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
            }
        }
        Ok((Self { inner, auth }, owner))
    }
}

#[cfg(unix)]
fn chown_path(path: &Path, uid: u32, gid: u32) {
    // Only effective when running as root; ignore EPERM in unprivileged tests.
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    if let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) {
        // SAFETY: `cpath` is NUL-terminated.
        unsafe {
            let _ = libc::chown(cpath.as_ptr(), uid, gid);
        }
    }
}

impl Listener for PeerAuthUnixListener {
    type Io = UnixStream;
    type Addr = PeerIdentity;

    async fn accept(&mut self) -> (Self::Io, Self::Addr) {
        loop {
            match self.inner.accept().await {
                Ok((stream, _)) => {
                    let Ok(cred) = stream.peer_cred() else {
                        debug!("dropping Unix peer: failed to read SO_PEERCRED");
                        continue;
                    };
                    let ctx = read_peer_selinux(&stream);
                    if let Some(identity) =
                        self.auth
                            .authorize(cred.uid(), cred.gid(), cred.pid(), ctx.as_deref())
                    {
                        return (stream, identity);
                    }
                    // Immediately drop unauthorized socket without reading any HTTP bytes.
                    drop(stream);
                }
                Err(err) => {
                    warn!("Unix socket accept error: {err}");
                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                }
            }
        }
    }

    fn local_addr(&self) -> io::Result<Self::Addr> {
        Ok(PeerIdentity {
            uid: 0,
            gid: 0,
            pid: Some(std::process::id() as i32),
            role: PeerRole::Root,
            selinux_context: None,
        })
    }
}

impl Connected<IncomingStream<'_, PeerAuthUnixListener>> for PeerIdentity {
    fn connect_info(stream: IncomingStream<'_, PeerAuthUnixListener>) -> Self {
        stream.remote_addr().clone()
    }
}

/// Rejects mutating requests from `PeerRole::App` when `allow_app_manage = false`.
pub async fn enforce_manage_policy(
    State(auth): State<PeerAuthConfig>,
    req: Request,
    next: Next,
) -> Response {
    if !auth.allow_app_manage {
        let is_app = req
            .extensions()
            .get::<ConnectInfo<PeerIdentity>>()
            .is_some_and(|ConnectInfo(id)| id.role == PeerRole::App);
        if is_app && is_mutating_request(req.method(), req.uri().path()) {
            return (
                StatusCode::FORBIDDEN,
                Json(KsuErrorBody::with_code(
                    "manage_disabled",
                    "App management is disabled in daemon.toml (allow_app_manage = false)",
                    "manage_disabled",
                )),
            )
                .into_response();
        }
    }
    next.run(req).await
}

fn is_mutating_request(method: &Method, path: &str) -> bool {
    if matches!(*method, Method::GET | Method::HEAD | Method::OPTIONS) {
        return false;
    }
    // Pure read-only validation/preview POST helpers remain allowed when read-only.
    if *method == Method::POST
        && matches!(
            path,
            "/ksu/config/validate"
                | "/ksu/config/validate-structure"
                | "/ksu/config/preview-overrides"
        )
    {
        return false;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selinux_boundary_checks_match_policy() {
        assert!(is_allowed_root_selinux(Some("u:r:ksu:s0")));
        assert!(is_allowed_root_selinux(Some("u:r:su:s0:c1,c2")));
        assert!(is_allowed_root_selinux(Some("u:r:magisk:s0")));
        assert!(!is_allowed_root_selinux(Some("u:r:untrusted_app:s0")));
        assert!(!is_allowed_root_selinux(None));

        assert!(is_allowed_app_selinux(Some(
            "u:r:untrusted_app:s0:c100,c256"
        )));
        assert!(is_allowed_app_selinux(Some("u:r:untrusted_app_all:s0")));
        assert!(is_allowed_app_selinux(Some("u:r:untrusted_app_32:s0")));
        assert!(!is_allowed_app_selinux(Some("u:r:shell:s0")));
        assert!(!is_allowed_app_selinux(Some("u:r:untrusted_app_foo:s0")));
    }

    #[test]
    fn mutating_request_classification() {
        assert!(!is_mutating_request(&Method::GET, "/ksu/status"));
        assert!(!is_mutating_request(&Method::POST, "/ksu/config/validate"));
        assert!(is_mutating_request(&Method::POST, "/ksu/runtime/stop"));
        assert!(is_mutating_request(&Method::PATCH, "/ksu/settings"));
        assert!(is_mutating_request(&Method::PUT, "/proxies/GLOBAL"));
        assert!(is_mutating_request(&Method::DELETE, "/connections/1"));
    }
}
