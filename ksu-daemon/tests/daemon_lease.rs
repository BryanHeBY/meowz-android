//! These tests require immediate nonblocking reacquisition after the last
//! file is dropped. Keep them in a test binary that never spawns children.
//! An unrelated fork can inherit even CLOEXEC descriptors until exec and
//! transiently retain the lease. Real process contention is tested separately
//! in unix_api_contract. Do not hide lock failures behind sleeps or retries.

use std::fs::{self, File};
use std::io;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};

use ksu_daemon::android_net::{cleanup_owned_network_state, owned_state_path, pending_cleanup};
use ksu_daemon::cli::{run_cli, CliArgs, CliCommand};
use ksu_daemon::storage::{lock_data_dir, Store};

#[test]
fn daemon_lease_interoperates_with_flock_without_replacing_the_file() {
    use std::os::fd::AsRawFd;

    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("daemon.lock");
    fs::write(&path, b"existing").unwrap();
    let peer = File::open(&path).unwrap();
    let inode = peer.metadata().unwrap().ino();
    let owner = lock_data_dir(dir.path()).unwrap();
    // SAFETY: peer owns a separate live descriptor for the same inode.
    let try_native = || unsafe { libc::flock(peer.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    assert_eq!(try_native(), -1);
    assert_eq!(io::Error::last_os_error().kind(), io::ErrorKind::WouldBlock);
    drop(owner);
    assert_eq!(try_native(), 0);
    let err = lock_data_dir(dir.path()).unwrap_err();
    assert!(matches!(
        err.downcast_ref::<std::fs::TryLockError>(),
        Some(std::fs::TryLockError::WouldBlock)
    ));
    drop(peer);
    let next = lock_data_dir(dir.path()).unwrap();
    assert_eq!(next.metadata().unwrap().ino(), inode);
    assert_eq!(fs::read(path).unwrap(), b"existing");
}

async fn cleanup(dir: &std::path::Path) -> anyhow::Result<()> {
    run_cli(CliArgs {
        socket: dir.join("test.sock"),
        command: CliCommand::Cleanup {
            data_dir: dir.to_owned(),
        },
    })
    .await
}

#[tokio::test]
async fn offline_cleanup_obeys_lease_and_never_assumes_missing_ownership() {
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path();
    let lease = lock_data_dir(dir).unwrap();
    assert!(cleanup(dir).await.is_err());
    drop(lease);
    cleanup(dir).await.unwrap();
    let store = Store::open(dir).unwrap();
    let path = owned_state_path(dir);
    std::fs::write(&path, "bad").unwrap();
    assert!(cleanup(dir).await.is_err());
    assert_eq!(std::fs::read_to_string(&path).unwrap(), "bad");
    std::fs::remove_file(&path).unwrap();
    std::fs::write(store.config_path(), "invalid").unwrap();
    assert!(cleanup(dir).await.is_err());
    std::fs::write(store.config_path(), "").unwrap();
    cleanup(dir).await.unwrap();
}

#[test]
fn recovery_obeys_the_core_lock_without_an_owned_json_or_backend_probe() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    Store::open(root).unwrap();
    let clean = || cleanup_owned_network_state(root, &Default::default());
    clean().unwrap();
    let boot = fs::read_to_string("/proc/sys/kernel/random/boot_id").unwrap();
    let path = root.join(format!("state/tproxy-{}.journal", boot.trim()));
    assert!(!path.exists());
    let file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(&path)
        .unwrap();
    let inode = file.metadata().unwrap().ino();
    meowz_common::fs_util::try_lock_exclusive(&file).unwrap();
    let busy = clean().unwrap_err();
    assert_eq!(busy.kind(), io::ErrorKind::WouldBlock);
    assert!(busy.to_string().contains("TPROXY journal"));
    assert!(std::error::Error::source(&busy).is_some());
    assert_eq!(pending_cleanup(root), ["tproxy"]);
    drop(file);
    clean().unwrap();
    assert!(pending_cleanup(root).is_empty());
    assert_eq!(fs::metadata(&path).unwrap().ino(), inode);
    fs::write(&path, b"torn").unwrap();
    assert_eq!(clean().unwrap_err().kind(), io::ErrorKind::InvalidData);
    assert_eq!(pending_cleanup(root), ["tproxy"]);
    assert_eq!(fs::read(&path).unwrap(), b"torn");
}
