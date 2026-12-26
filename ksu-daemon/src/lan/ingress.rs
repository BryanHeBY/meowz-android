//! Forwarded traffic has no Android application UID. Keep this opt-in
//! PREROUTING lease separate from Core's OUTPUT/lo policy. It owns neither
//! the sockets, the policy routes, nor Core's chains. The caller holds the
//! daemon lease, installs Core first, and withdraws this lease first.
use std::{
    fs, io,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

use meowz_listener::tproxy::FirewallBackend;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::storage::{read_text_nofollow, write_json_atomic, DaemonConfig};

mod filter;
mod platform;

#[cfg(test)]
mod tests;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Ingress {
    pub name: String,
    pub index: u32,
    pub sources: Vec<String>,
}

type Backends = (Option<FirewallBackend>, Option<FirewallBackend>);
static GATE: Mutex<()> = Mutex::new(());

/// Never replay command text from disk. Derive object names from a random
/// identity and re-read their exact live rules before every replacement.
/// 'seen' is absent only during a write-ahead window. Each live rule must
/// also bear the corresponding unique label, even in that window.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Receipt {
    id: Uuid,
    v6: bool,
    nft: bool,
    count: usize,
    seen: Option<Vec<String>>,
}

impl Receipt {
    fn name(&self) -> String {
        // The iptables userspace limit is 28 characters including the NUL.
        format!("MZL{}", &self.id.simple().to_string()[..24])
    }
    fn family(&self) -> &'static str {
        if self.v6 {
            "ip6"
        } else {
            "ip"
        }
    }
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Ledger {
    boot: Uuid,
    netns: u64,
    items: Vec<Receipt>,
}

fn conflict() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "unverified LAN forwarding lease",
    )
}

fn scope() -> io::Result<(Uuid, u64)> {
    let boot = fs::read_to_string("/proc/sys/kernel/random/boot_id")?;
    let boot = Uuid::parse_str(boot.trim()).map_err(|_| conflict())?;
    let netns = fs::metadata("/proc/self/ns/net")?.ino();
    if boot.is_nil() || netns == 0 {
        return Err(conflict());
    }
    Ok((boot, netns))
}

fn location(root: &Path) -> io::Result<PathBuf> {
    let dir = root.join("state");
    let meta = fs::symlink_metadata(&dir)?;
    // SAFETY: geteuid takes no arguments and cannot fail.
    let uid = unsafe { libc::geteuid() };
    if !root.is_absolute() || !meta.is_dir() || meta.uid() != uid || meta.mode() & 0o022 != 0 {
        return Err(conflict());
    }
    Ok(dir.join("lan-ingress-v1.json"))
}

fn read(root: &Path) -> io::Result<Option<Ledger>> {
    let path = match location(root) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        result => result?,
    };
    let meta = match fs::symlink_metadata(&path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        result => result?,
    };
    // SAFETY: geteuid takes no arguments and cannot fail.
    let uid = unsafe { libc::geteuid() };
    if !meta.is_file() || meta.uid() != uid || meta.nlink() != 1 || meta.mode() & 0o077 != 0 {
        return Err(conflict());
    }
    let text = read_text_nofollow(&path).map_err(io::Error::other)?;
    let ledger: Ledger = serde_json::from_str(&text).map_err(|_| conflict())?;
    if ledger.boot.is_nil() || ledger.netns == 0 || !(1..=4).contains(&ledger.items.len()) {
        return Err(conflict());
    }
    for (i, item) in ledger.items.iter().enumerate() {
        if item.id.is_nil()
            || !(1..=65536).contains(&item.count)
            || ledger.items[..i]
                .iter()
                .any(|other| other.name() == item.name())
        {
            return Err(conflict());
        }
    }
    Ok(Some(ledger))
}

fn save(root: &Path, ledger: &Ledger) -> io::Result<()> {
    let path = location(root)?;
    if ledger.items.is_empty() {
        fs::remove_file(&path)?;
    } else {
        write_json_atomic(&path, ledger).map_err(io::Error::other)?;
    }
    fs::File::open(root.join("state"))?.sync_all()
}

pub(crate) fn pending(root: &Path) -> bool {
    !matches!(read(root), Ok(None))
}

/// Unchanged user settings do not imply Android kept our rules. Only a
/// fully committed, current generation may keep showing as active.
pub(super) fn verify_active(root: &Path) -> io::Result<()> {
    let _guard = GATE.lock();
    check_live(root, &mut platform::System)
}

fn check_live(root: &Path, fw: &mut impl Firewall) -> io::Result<()> {
    let ledger = read(root)?.ok_or_else(conflict)?;
    if (ledger.boot, ledger.netns) != scope()? {
        return Err(conflict());
    }
    let mut checked = [false; 2];
    for item in &ledger.items {
        let index = usize::from(item.v6);
        if checked[index] || item.seen.is_none() || verify(fw, item)?.is_none() {
            return Err(conflict());
        }
        checked[index] = true;
    }
    Ok(())
}

pub(crate) fn cleanup(root: &Path) -> io::Result<()> {
    let _guard = GATE.lock();
    retire(root, &mut platform::System)
}

/// Cross-boot identities prove no current ownership. A new boot may forget a
/// receipt only after a read-only check proves its exact objects absent.
fn retire(root: &Path, fw: &mut impl Firewall) -> io::Result<()> {
    let Some(mut ledger) = read(root)? else {
        return Ok(());
    };
    let (boot, netns) = scope()?;
    if boot == ledger.boot && netns != ledger.netns {
        return Err(conflict());
    }
    let mut failure = None;
    for old in &ledger.items {
        let result = (|| {
            if let Some(live) = verify(fw, old)? {
                if boot != ledger.boot {
                    return Err(conflict());
                }
                fw.replace(Some((old, live)), None)?;
                if fw.inspect(old)?.is_some() {
                    return Err(conflict());
                }
            }
            Ok(())
        })();
        if let Err(err) = result {
            failure = Some(err);
        }
    }
    if let Some(err) = failure {
        return Err(err);
    }
    ledger.items.clear();
    save(root, &ledger)
}

struct Batch {
    owner: Receipt,
    create: String,
}

trait Firewall {
    fn index(&self, name: &str) -> io::Result<u32>;
    fn inspect(&mut self, owner: &Receipt) -> io::Result<Option<Vec<String>>>;
    fn replace(
        &mut self,
        old: Option<(&Receipt, Vec<String>)>,
        new: Option<&Batch>,
    ) -> io::Result<()>;
}

fn verify(fw: &mut impl Firewall, owner: &Receipt) -> io::Result<Option<Vec<String>>> {
    let live = fw.inspect(owner)?;
    if matches!((&owner.seen, &live), (Some(old), Some(now)) if old != now) {
        return Err(conflict());
    }
    Ok(live)
}

pub(super) fn reconcile(
    root: &Path,
    rules: &[Ingress],
    bypass: &[String],
    port: u16,
    cfg: &DaemonConfig,
    backends: Backends,
) -> io::Result<()> {
    let _guard = GATE.lock();
    update(
        root,
        rules,
        bypass,
        port,
        cfg,
        backends,
        &mut platform::System,
    )
}

fn update(
    root: &Path,
    rules: &[Ingress],
    bypass: &[String],
    port: u16,
    cfg: &DaemonConfig,
    backends: Backends,
    fw: &mut impl Firewall,
) -> io::Result<()> {
    if rules.is_empty() {
        return retire(root, fw);
    }
    let result = (|| {
        let check_indices = |fw: &dyn Firewall| -> io::Result<()> {
            for rule in rules {
                if fw.index(&rule.name)? != rule.index {
                    return Err(io::Error::other("LAN interface changed"));
                }
            }
            Ok(())
        };
        let batches = filter::build(rules, bypass, port, cfg, backends)?;
        check_indices(fw)?;
        let (boot, netns) = scope()?;
        let old = read(root)?;
        if old
            .as_ref()
            .is_some_and(|l| l.boot != boot || l.items.iter().any(|o| o.seen.is_none()))
        {
            // Interrupted transition. Neither generation is authoritative.
            retire(root, fw)?;
        } else if old.as_ref().is_some_and(|l| l.netns != netns) {
            return Err(conflict());
        }
        let previous = read(root)?.map(|l| l.items).unwrap_or_default();
        let mut ledger = Ledger {
            boot,
            netns,
            items: previous.clone(),
        };
        for batch in &batches {
            if fw.inspect(&batch.owner)?.is_some() {
                return Err(conflict());
            }
            ledger.items.push(batch.owner.clone());
        }
        // Persist both identities before each family can atomically swap.
        save(root, &ledger)?;
        for old in &previous {
            if let Some(live) = verify(fw, old)? {
                let next = batches
                    .iter()
                    .find(|b| b.owner.v6 == old.v6 && b.owner.nft == old.nft);
                fw.replace(Some((old, live)), next)?;
                if fw.inspect(old)?.is_some() {
                    return Err(conflict());
                }
            } else {
                // Losing a live chain behind our back is a failed update.
                return Err(conflict());
            }
        }
        let mut confirmed = Vec::new();
        for batch in &batches {
            let mut owner = batch.owner.clone();
            if !previous
                .iter()
                .any(|o| o.v6 == owner.v6 && o.nft == owner.nft)
            {
                fw.replace(None, Some(batch))?;
            }
            owner.seen = Some(fw.inspect(&owner)?.ok_or_else(conflict)?);
            confirmed.push(owner);
        }
        check_indices(fw)?;
        ledger.items = confirmed;
        save(root, &ledger)
    })();
    // An old address, a broader former whitelist or an unconfirmed family
    // cannot be rolled forward. Drop both generations, leaving Core intact.
    if let Err(error) = result {
        retire(root, fw)?;
        return Err(error);
    }
    Ok(())
}
