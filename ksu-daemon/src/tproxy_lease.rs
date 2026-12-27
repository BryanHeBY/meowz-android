//! One boot-scoped journal per daemon data directory. The core owns its inode,
//! lock, namespace checks and receipt format. A host-side PID or a matching
//! route table is never sufficient evidence for deleting a firewall rule.
use std::{
    fs, io,
    path::{Path, PathBuf},
};

use meowz_listener::tproxy::{
    FirewallBackendPreference, TproxyFirewall, TproxyFirewallPlan, TproxyRollbackError,
};
use parking_lot::Mutex;
use uuid::Uuid;

// The core takes a nonblocking exclusive lock. Serialize the short status
// probe with enter/recover so our own observer cannot cause WouldBlock.
// Only one daemon manages this process. Status never waits on firewall I/O.
static JOURNAL_GATE: Mutex<()> = Mutex::new(());

fn journal_path(data_dir: &Path) -> io::Result<PathBuf> {
    let boot = fs::read_to_string("/proc/sys/kernel/random/boot_id")?;
    let boot = Uuid::parse_str(boot.trim()).map_err(io::Error::other)?;
    if !data_dir.is_absolute() || boot.is_nil() {
        return Err(io::Error::other("invalid TPROXY lease scope"));
    }
    Ok(data_dir
        .join("state")
        .join(format!("tproxy-{boot}.journal")))
}

// Don't require procfs when the daemon has never used TPROXY. Refuse to
// follow links, including dangling ones. Only ENOENT means first use.
fn existing(data_dir: &Path) -> io::Result<Option<PathBuf>> {
    let dir = data_dir.join("state");
    match fs::symlink_metadata(&dir) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Ok(m) if m.is_dir() => (),
        Ok(_) => return Err(io::Error::other("invalid state directory")),
        Err(e) => return Err(e),
    }
    let mut found = false;
    for entry in fs::read_dir(&dir)? {
        let name = entry?.file_name();
        let name = name.to_string_lossy();
        if name.starts_with("tproxy-") && name.ends_with(".journal") {
            found = true;
            break;
        }
    }
    if !found {
        return Ok(None);
    }
    let path = journal_path(data_dir)?;
    match fs::symlink_metadata(&path) {
        Ok(m) if m.is_file() => Ok(Some(path)),
        Ok(_) => Err(io::Error::other("invalid TPROXY journal file")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

/// Called only under the daemon lease and when no local guard is active.
/// The core checks the lock even for an empty journal.
pub(crate) fn recover(data_dir: &Path) -> io::Result<()> {
    if let Some(path) = existing(data_dir)? {
        let _access = JOURNAL_GATE.lock();
        TproxyFirewall::cleanup_stale_with_journal(path)?;
    }
    Ok(())
}

/// Status must never replay a journal. Use the lock and metadata only.
pub(crate) fn pending(data_dir: &Path) -> bool {
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    fn check(data_dir: &Path) -> io::Result<bool> {
        let Some(path) = existing(data_dir)? else {
            return Ok(false);
        };
        let Some(_access) = JOURNAL_GATE.try_lock() else {
            return Ok(true);
        };
        // Mirror Core's Journal::open ownership checks for this boot. An
        // empty file in an untrusted directory cannot be recovered either.
        // SAFETY: geteuid takes no arguments and cannot fail.
        let uid = unsafe { libc::geteuid() };
        let parent = fs::symlink_metadata(data_dir.join("state"))?;
        if !parent.is_dir() || parent.uid() != uid || parent.mode() & 0o022 != 0 {
            return Ok(true);
        }
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)?;
        meowz_common::fs_util::try_lock_exclusive(&file)?;
        let m = file.metadata()?;
        Ok(!m.is_file()
            || m.len() != 0
            || m.uid() != uid
            || m.nlink() != 1
            || m.mode() & 0o077 != 0)
    }
    check(data_dir).unwrap_or(true)
}

type Cleanup = Box<dyn FnMut() -> io::Result<()> + Send>;

/// Retry through the *same* guard. Calling crash recovery with a live
/// rollback handle would fight our own lock and discard partial progress.
/// All lifecycle mutations are serialized by EngineManager::lifecycle_lock.
#[derive(Default)]
pub(crate) struct TproxyLease(Mutex<Option<Cleanup>>);

impl TproxyLease {
    pub(crate) fn apply(
        &self,
        dir: &Path,
        plan: TproxyFirewallPlan,
        pref: FirewallBackendPreference,
    ) -> io::Result<TproxyFirewall> {
        if self.0.lock().is_some() {
            return Err(io::Error::other("TPROXY cleanup pending"));
        }
        let path = journal_path(dir)?;
        let _access = JOURNAL_GATE.lock();
        match TproxyFirewall::apply_with_journal(plan, pref, path) {
            Ok(fw) => Ok(fw),
            Err(err) => {
                let kind = err.kind();
                let mut rollback = err.downcast::<TproxyRollbackError>()?;
                let cause = rollback.to_string();
                self.retire(Box::new(move || rollback.retry_cleanup()));
                Err(io::Error::new(kind, cause))
            }
        }
    }

    pub(crate) fn release(&self, mut fw: TproxyFirewall) {
        self.retire(Box::new(move || fw.teardown()));
    }

    fn retire(&self, cleanup: Cleanup) {
        let mut slot = self.0.lock();
        debug_assert!(slot.is_none());
        *slot = Some(cleanup);
        drop(slot);
        if let Err(err) = self.retry() {
            tracing::warn!("TPROXY cleanup pending, retaining guard: {err}");
        }
    }

    pub(crate) fn pending(&self) -> bool {
        self.0.try_lock().is_none_or(|slot| slot.is_some())
    }

    pub(crate) fn retry(&self) -> io::Result<()> {
        let mut slot = self.0.lock();
        if let Some(cleanup) = slot.as_mut() {
            cleanup()?;
            *slot = None;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::{symlink, OpenOptionsExt};

    // A production process has one data store. Tests create several in a
    // single process, so one case's deliberately busy gate must not change
    // another case's idle readback. Never hold JOURNAL_GATE across a probe.
    static JOURNAL_CASE: Mutex<()> = Mutex::new(());

    #[test]
    fn retry_retains_the_exact_guard_until_success() {
        let lease = TproxyLease::default();
        let mut count = 0;
        lease.retire(Box::new(move || {
            count += 1;
            match count {
                1 | 2 => Err(io::Error::other("busy")),
                3 => Ok(()),
                _ => panic!("guard cleaned twice"),
            }
        }));
        assert!(lease.pending());
        assert!(lease.retry().is_err());
        assert!(lease.pending());
        lease.retry().unwrap();
        assert!(!lease.pending());
        lease.retry().unwrap();
    }

    #[test]
    fn recovery_obeys_the_core_lock_without_an_owned_json_or_backend_probe() {
        use crate::android_net::{cleanup_owned_network_state, pending_cleanup};
        let _lease_window = crate::TEST_FORK_GATE.blocking_read();
        let _case = JOURNAL_CASE.lock();
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        crate::storage::Store::open(root).unwrap();
        let clean = || cleanup_owned_network_state(root, &Default::default());
        clean().unwrap();
        let path = journal_path(root).unwrap();
        assert!(!path.exists());
        let file = fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(&path)
            .unwrap();
        // An in-progress apply/recover owns the gate. A concurrent status
        // read must report pending without touching the core file lock.
        let applying = JOURNAL_GATE.lock();
        assert_eq!(pending_cleanup(root), ["tproxy"]);
        use std::os::unix::fs::MetadataExt;
        let inode = file.metadata().unwrap().ino();
        meowz_common::fs_util::try_lock_exclusive(&file).unwrap();
        drop(applying);
        assert_eq!(recover(root).unwrap_err().kind(), io::ErrorKind::WouldBlock);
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

    #[test]
    fn empty_journal_in_untrusted_directory_is_not_clean() {
        use crate::android_net::{cleanup_owned_network_state, pending_cleanup};
        use std::os::unix::fs::{MetadataExt, PermissionsExt};
        let _case = JOURNAL_CASE.lock();
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        crate::storage::Store::open(root).unwrap();
        let path = journal_path(root).unwrap();
        let parent = path.parent().unwrap();
        let file = fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(&path)
            .unwrap();
        let clean = || cleanup_owned_network_state(root, &Default::default());
        fs::set_permissions(parent, fs::Permissions::from_mode(0o770)).unwrap();
        assert_eq!(
            recover(root).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        // Both ownership ledgers live in this state directory. If it is
        // untrusted, neither TPROXY nor forwarding can be proven clean.
        assert_eq!(pending_cleanup(root), ["forwarding", "tproxy"]);
        assert_eq!(clean().unwrap_err().kind(), io::ErrorKind::InvalidData);
        assert_eq!(fs::metadata(parent).unwrap().mode() & 0o777, 0o770);
        fs::set_permissions(parent, fs::Permissions::from_mode(0o700)).unwrap();
        clean().unwrap();
        assert!(pending_cleanup(root).is_empty());
        assert_eq!(
            fs::metadata(&path).unwrap().ino(),
            file.metadata().unwrap().ino()
        );
    }

    #[test]
    fn recovery_is_boot_scoped_and_refuses_links() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        crate::storage::Store::open(root).unwrap();
        let path = journal_path(root).unwrap();
        let old = path.with_file_name("tproxy-previous.journal");
        fs::write(&old, b"not ours").unwrap();
        recover(root).unwrap();
        assert!(!pending(root));
        symlink(&old, &path).unwrap();
        assert!(recover(root).is_err());
        assert!(pending(root));
        assert_eq!(fs::read(&old).unwrap(), b"not ours");
    }
}
