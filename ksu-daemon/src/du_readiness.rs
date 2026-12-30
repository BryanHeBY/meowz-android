//! Opt-in private readiness endpoint for the DroidUnit foreground owner.
//! The normal MeowZ business UDS and protocol are unchanged.
use std::fs;
use std::io;
use std::os::unix::fs::{FileTypeExt, MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use tokio::net::UnixListener;
use tokio::signal::unix::Signal;
use tokio_util::sync::CancellationToken;

use crate::peer_auth::ControlSocketOwner;

pub const READY_SOCKET: &str = "du-ready.sock";

fn bind_private(dir: &Path) -> io::Result<(UnixListener, ControlSocketOwner)> {
    let m = fs::symlink_metadata(dir)?;
    // The actual Android mode additionally requires uid 0 in run_serve.
    if !m.is_dir() || m.uid() != unsafe { libc::geteuid() } || m.mode() & 0o777 != 0o700 {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "DU readiness requires a private owned state directory",
        ));
    }
    let path = dir.join(READY_SOCKET);
    match fs::symlink_metadata(&path) {
        Ok(m) if m.file_type().is_socket() => {
            let old = ControlSocketOwner::capture(&path)?;
            match std::os::unix::net::UnixStream::connect(&path) {
                Err(e) if e.kind() == io::ErrorKind::ConnectionRefused => {
                    old.remove_if_current()?
                }
                Err(e) => return Err(e),
                Ok(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::AddrInUse,
                        "live DU readiness socket",
                    ))
                }
            }
        }
        Ok(_) => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "foreign DU readiness path",
            ))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => (),
        Err(e) => return Err(e),
    }
    let listener = UnixListener::bind(&path)?;
    let owner = ControlSocketOwner::capture(&path)?;
    if let Err(error) = fs::set_permissions(&path, fs::Permissions::from_mode(0o600)) {
        let _ = owner.remove_if_current();
        return Err(error);
    }
    Ok((listener, owner))
}

pub async fn serve_after_label(
    dir: PathBuf,
    mut label_signal: Signal,
    cancelled: CancellationToken,
) -> Result<()> {
    // The DU parent verifies actual PID and business socket ping/SELinux/DAC,
    // then sends SIGUSR1 to this exact foreground child. No app can signal it.
    tokio::select! {
        biased;
        _ = cancelled.cancelled() => return Ok(()),
        value = label_signal.recv() => anyhow::ensure!(value.is_some(), "DU readiness signal closed"),
    };
    if cancelled.is_cancelled() {
        return Ok(());
    }
    let (listener, owner) = bind_private(&dir).context("bind DU readiness socket")?;
    let result: io::Result<()> = loop {
        tokio::select! {
            biased;
            _ = cancelled.cancelled() => break Ok(()),
            accepted = listener.accept() => match accepted {
                Ok((stream, _)) => drop(stream), // readiness only; no request parsing
                Err(error) => break Err(error),
            }
        }
    };
    drop(listener);
    owner
        .remove_if_current()
        .context("release DU readiness socket")?;
    // Never report a clean stop when a foreign replacement survives.
    match fs::symlink_metadata(dir.join(READY_SOCKET)) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => (),
        _ => anyhow::bail!("DU readiness path survived owned cleanup"),
    }
    result.context("serve DU readiness socket")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[tokio::test]
    async fn private_ready_socket_rejects_foreign_object_and_live_peer() {
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let path = dir.path().join(READY_SOCKET);
        fs::write(&path, b"untouched").unwrap();
        assert!(bind_private(dir.path()).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"untouched");
        fs::remove_file(&path).unwrap();
        let other = dir.path().join("other");
        fs::write(&other, b"preserved").unwrap();
        symlink(&other, &path).unwrap();
        assert!(bind_private(dir.path()).is_err());
        assert_eq!(fs::read(&other).unwrap(), b"preserved");
        fs::remove_file(&path).unwrap();
        let (listener, owner) = bind_private(dir.path()).unwrap();
        assert_eq!(fs::symlink_metadata(&path).unwrap().mode() & 0o777, 0o600);
        assert!(bind_private(dir.path()).is_err());
        drop(listener);
        owner.remove_if_current().unwrap();
        assert!(!path.exists());
    }

    #[tokio::test]
    async fn private_ready_socket_rejects_unsafe_parent_and_recovers_stale() {
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o755)).unwrap();
        assert!(bind_private(dir.path()).is_err());
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let path = dir.path().join(READY_SOCKET);
        let stale = std::os::unix::net::UnixListener::bind(&path).unwrap();
        drop(stale);
        let (listener, owner) = bind_private(dir.path()).unwrap();
        drop(listener);
        owner.remove_if_current().unwrap();
        assert!(!path.exists());
    }
}
