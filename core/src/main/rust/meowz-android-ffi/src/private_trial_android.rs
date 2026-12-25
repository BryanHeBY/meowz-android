//! Private Android trial arm attached to the existing native Run. No
//! second VpnService, no separate identity from an APK/Intent or config JSON.

use std::{
    ffi::c_void,
    fs, io,
    os::fd::{AsFd, BorrowedFd},
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    ptr::{self, NonNull},
    sync::{atomic::Ordering, Arc},
    time::Duration,
};

use anyhow::{ensure, Context, Result};
use jni::{
    objects::{JObject, JString, JValue},
    JNIEnv,
};
use meowz_android_rusttier_shared_tun::{
    android_underlay::AndroidUnderlay,
    mailbox::AttachmentMailbox,
    meowz_ffi::{PacketApi, PacketBuffer, PacketView, WorkerQueue},
    physical::PhysicalOffer,
    private_owner::ReceiptDirectory,
    private_runtime::{prepare_private_runtime, ReadyPrivateRuntime},
    private_ui::{Action, Failure, OwnerTags},
    worker::Worker,
};
use serde::Deserialize;
use tokio::sync::{watch, Notify};

use crate::{ffi::*, runtime, Attachment, AttachmentContext, Run};

const PIN: &str = "b34925f7075f6054d699eb17e269568405611bbc";
const SOURCE_SHA: &str = "8ded2ff75f3b778ef45e28c3b42a34fa0fc8a56c3dd6119a857960692c892e9b";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct OwnerContext {
    profile: u64,
    digest: String,
    physical_epoch: i64,
}

fn owner_context(
    env: &mut JNIEnv<'_>,
    service: &JObject<'_>,
    ticket: &str,
    attachment: i64,
) -> Result<OwnerContext> {
    let ticket = env.new_string(ticket)?;
    let value = env
        .call_method(
            service,
            "rustTierPrivateOwnerContext",
            "(Ljava/lang/String;J)Ljava/lang/String;",
            &[JValue::Object(ticket.as_ref()), JValue::Long(attachment)],
        )?
        .l()?;
    ensure!(!value.is_null(), "RustTier private VPN owner unavailable");
    let value = crate::read(env, &JString::from(value))?;
    ensure!(
        value.len() <= 1024,
        "RustTier private owner context oversized"
    );
    Ok(serde_json::from_str(&value)?)
}

fn protected_directory(env: &mut JNIEnv<'_>, service: &JObject<'_>) -> Result<PathBuf> {
    let context = env
        .call_method(
            service,
            "createDeviceProtectedStorageContext",
            "()Landroid/content/Context;",
            &[],
        )?
        .l()?;
    let directory = env
        .call_method(context, "getNoBackupFilesDir", "()Ljava/io/File;", &[])?
        .l()?;
    let path = env
        .call_method(directory, "getAbsolutePath", "()Ljava/lang/String;", &[])?
        .l()?;
    let path = PathBuf::from(crate::read(env, &JString::from(path))?);
    ensure!(
        path.is_absolute(),
        "Private Android owner directory unavailable"
    );
    Ok(path.join("rusttier-private-v1"))
}

fn private_state_directory(base: &Path) -> Result<PathBuf> {
    let state = base.join("rusttier-private-node");
    match fs::DirBuilder::new().mode(0o700).create(&state) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
        Err(e) => return Err(e.into()),
    }
    let metadata = fs::symlink_metadata(&state)?;
    ensure!(
        metadata.is_dir()
            && metadata.uid() == unsafe { libc::geteuid() }
            && metadata.mode() & 0o077 == 0,
        "RustTier state directory is not app-private"
    );
    Ok(state)
}

pub(crate) struct Prepared {
    ready: Option<ReadyPrivateRuntime>,
    underlay: Arc<AndroidUnderlay>,
    physical: PhysicalOffer,
}

impl Drop for Prepared {
    fn drop(&mut self) {
        if let Some(ready) = self.ready.take() {
            let _ = runtime().block_on(ready.stop());
        }
    }
}

pub(crate) fn prepare(
    env: &mut JNIEnv<'_>,
    service: &JObject<'_>,
    ticket: &str,
    attachment: i64,
    owner_plan: &serde_json::Value,
    tun_plan: &crate::tun_address_plan::Plan,
) -> Result<Prepared> {
    let owner = owner_context(env, service, ticket, attachment)?;
    let physical = PhysicalOffer::new(owner.physical_epoch, true)?;
    let base = protected_directory(env, service)?;
    let anchor = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&base)?;
    let directory = ReceiptDirectory::from_trusted_owner(anchor.as_fd())?;
    let pending = directory.prepare(
        owner.profile,
        &owner.digest,
        attachment,
        physical.wire_generation(),
    )?;
    let state = private_state_directory(&base)?;
    let underlay = Arc::new(AndroidUnderlay::new(env, service, ticket)?);
    let plan = serde_json::to_vec(owner_plan)?;
    let ready = runtime().block_on(prepare_private_runtime(
        &state,
        tun_plan.ipv4.parse()?,
        tun_plan.dns,
        &plan,
        pending,
        ticket,
        attachment,
        physical.wire_generation(),
        underlay.as_ref(),
    ))?;
    Ok(Prepared {
        ready: Some(ready),
        underlay,
        physical,
    })
}

pub(crate) struct LiveWorker {
    worker: Worker,
    physical: watch::Sender<PhysicalOffer>,
    gate: meowz_android_rusttier_shared_tun::private_runtime::TrialUnderlayGate,
    generation: i64,
}
impl LiveWorker {
    pub(crate) fn mailbox(&self) -> std::sync::Weak<AttachmentMailbox> {
        self.worker.mailbox()
    }
    pub(crate) fn fence(&self) {
        // Invoke before the normal Run releases its callback or C handle.
        let _ = self.gate.publish_max_epoch(self.generation + 1);
        if let Ok(offer) = PhysicalOffer::new(self.generation / 2 + 1, false) {
            self.physical.send_replace(offer);
        }
    }
    pub(crate) fn retire(&mut self, timeout: Duration) -> bool {
        self.fence();
        self.worker.retire(timeout)
    }
}

const PACKETS: PacketApi = PacketApi { arm, submit, drain };
unsafe extern "C" fn arm(a: *const c_void, mask: u32, out: *mut u32) -> i32 {
    unsafe { meowz_packets_arm(a.cast(), mask, out) }
}
unsafe extern "C" fn submit(
    a: *const c_void,
    p: *const PacketView,
    n: usize,
    out: *mut usize,
) -> i32 {
    unsafe { meowz_packets_submit(a.cast(), p.cast(), n, out) }
}
unsafe extern "C" fn drain(
    a: *const c_void,
    p: *mut PacketBuffer,
    n: usize,
    out: *mut usize,
) -> i32 {
    unsafe { meowz_packets_drain(a.cast(), p.cast(), n, out) }
}

pub(crate) unsafe extern "C" fn packets_ready(ctx: *mut c_void, readiness: u32) {
    if readiness & MEOWZ_PACKETS_READABLE != 0 {
        let ctx = unsafe { &*ctx.cast::<AttachmentContext>() };
        ctx.private_packets_ready.notify_one();
    }
}

/// The upper MeowZ engine consumes its packet queue. Only the actual
/// RustTier worker may consume the service's sole TUN descriptor.
pub(crate) fn attach(
    run: &mut Run,
    fd: i32,
    spec: &meowz_attachment_config,
    context: Box<AttachmentContext>,
    mut prepared: Prepared,
) -> Result<i32> {
    ensure!(fd >= 0, "Invalid sole VPN TUN descriptor");
    let mut handle = ptr::null_mut();
    status(
        unsafe { meowz_attachment_from_packets(run.engine, spec, &mut handle) },
        "Attach RustTier packet queue",
    )?;
    let raw = NonNull::new(handle)
        .context("No RustTier packet attachment")?
        .as_ptr() as usize;
    let packet_ready: Arc<Notify> = context.private_packets_ready.clone();
    run.attachment = Some(Attachment {
        handle,
        context,
        private_worker: None,
    });
    if let Err(error) = status(
        unsafe { meowz_attachment_wait_ready(handle, crate::READY_MS) },
        "Prepare RustTier packet queue",
    ) {
        *crate::LAST_ERROR.lock() = error.to_string();
        return Ok(if run.stop_attachment() { -1 } else { -2 });
    }
    let ready = prepared
        .ready
        .take()
        .context("RustTier candidate consumed")?;
    let gate = ready.underlay_gate();
    let (physical, rx) = watch::channel(prepared.physical);
    let worker = Worker::spawn_prepared_private(
        unsafe { BorrowedFd::borrow_raw(fd) },
        ready,
        move || {
            let raw = NonNull::new(raw as *mut c_void).ok_or(io::ErrorKind::InvalidInput)?;
            Ok(unsafe { WorkerQueue::new(raw, PACKETS) })
        },
        packet_ready,
        prepared.underlay.clone(),
        rx,
    );
    let worker = match worker {
        Ok(worker) => worker,
        Err(error) => {
            *crate::LAST_ERROR.lock() = error.to_string();
            return Ok(if run.stop_attachment() { -1 } else { -2 });
        }
    };
    let Some(a) = run.attachment.as_mut() else {
        unreachable!("RustTier queue installed")
    };
    a.private_worker = Some(LiveWorker {
        worker,
        physical,
        gate,
        generation: prepared.physical.wire_generation(),
    });
    let ready = a
        .private_worker
        .as_mut()
        .unwrap()
        .worker
        .await_started(Duration::from_millis(crate::READY_MS.into()));
    if let Err(error) = ready {
        *crate::LAST_ERROR.lock() = error.to_string();
        return Ok(if run.stop_attachment() { -1 } else { -2 });
    }
    run.attachment
        .as_ref()
        .unwrap()
        .context
        .notify
        .store(true, Ordering::Release);
    Ok(0)
}

pub(crate) fn read_snapshot(
    mailbox: std::sync::Weak<AttachmentMailbox>,
    observe: bool,
) -> io::Result<serde_json::Value> {
    let mailbox = mailbox.upgrade().ok_or(io::ErrorKind::BrokenPipe)?;
    let actual = runtime().block_on(mailbox.private_snapshot(observe))?;
    Ok(serde_json::json!({
        "backend":"rusttier-one", "sdkVersion":"0.1.0", "sdkSource":PIN,
        "sdkSourceArchiveSha256":if cfg!(meowz_rusttier_trial_verified_nondiagnostic) { Some(SOURCE_SHA) } else { None },
        "fullNativeDiagnosticsEnabled":if cfg!(meowz_rusttier_trial_verified_nondiagnostic) { Some(false) } else { None },
        "verifiedCurrentPrivateScope":true,
        "supportedOperations": match cfg!(meowz_rusttier_trial_verified_nondiagnostic) {
             true => &["ObservePeers", "RequestPeerIps","UpdatePeerNames","InspectMoon"][..],
             false => &[][..],
        },
        "controllerScopeReady":actual.trial.controller_scope_ready, "connection":actual.trial.snapshot, "events":actual.events
    }))
}

pub(crate) fn command(
    mailbox: std::sync::Weak<AttachmentMailbox>,
    owner: OwnerTags,
    request: &str,
) -> serde_json::Value {
    let result = (|| {
        let action = Action::parse(request)?;
        let live = mailbox.upgrade().ok_or(Failure::Stale)?;
        runtime().block_on(live.private_action(owner, action))
    })();
    match result {
        Ok(value) => serde_json::json!({"ok":true,"value":value}),
        Err(e) => e.json(),
    }
}

pub(crate) use meowz_android_rusttier_shared_tun::private_ui::OwnerTags as UiOwnerTags;
