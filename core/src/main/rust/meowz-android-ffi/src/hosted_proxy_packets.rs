//! MeowZ 1.4.1 packet attachment for the hosted VPN actor. This attachment never owns a TUN descriptor.

use super::*;
use jni::objects::JByteArray;
use std::os::fd::{AsRawFd, FromRawFd, IntoRawFd, OwnedFd};

const DEFAULT_PACKET_MTU: u16 = 1500;
const READABLE: u32 = MEOWZ_PACKETS_READABLE;
const WRITABLE: u32 = MEOWZ_PACKETS_WRITABLE;
const WOULD_BLOCK: meowz_status = MEOWZ_WOULD_BLOCK as _;

pub(super) struct Wake {
    fd: OwnedFd,
    network_generation: u64,
    egress_fence_epoch: u64,
    mtu: u16,
    // Reuse the attachment-sized buffer under the existing RUN/attachment lease.
    // The readiness callback only touches the wake descriptor.
    packet_buffer: Mutex<Vec<i8>>,
}

pub(super) fn advance_egress_fence_for_availability(egress_fence_epoch: &mut u64, available: bool) {
    if !available {
        *egress_fence_epoch = egress_fence_epoch.wrapping_add(1);
    }
}

fn wake_matches_run(
    wake_network_gen: u64,
    wake_egress_fence: u64,
    run_network_gen: u64,
    run_egress_fence: u64,
) -> bool {
    wake_network_gen == run_network_gen && wake_egress_fence == run_egress_fence
}

impl Wake {
    fn create(network_generation: u64, egress_fence_epoch: u64, mtu: u16) -> Result<Self> {
        let fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
        if fd < 0 {
            return Err(std::io::Error::last_os_error())
                .context("Create proxy packet wake descriptor");
        }
        Ok(Self {
            fd: unsafe { OwnedFd::from_raw_fd(fd) },
            network_generation,
            egress_fence_epoch,
            mtu,
            packet_buffer: Mutex::new(vec![0; usize::from(mtu)]),
        })
    }

    fn matches_egress(&self, network_generation: u64, egress_fence_epoch: u64) -> bool {
        wake_matches_run(
            self.network_generation,
            self.egress_fence_epoch,
            network_generation,
            egress_fence_epoch,
        )
    }
}

fn configured_mtu(config: &serde_json::Value) -> Result<u16> {
    let Some(value) = config.get("hosted_packet_mtu") else {
        return Ok(DEFAULT_PACKET_MTU);
    };
    // Match the published Core attachment contract (u16 MTU, minimum 1280).
    value
        .as_u64()
        .and_then(|value| u16::try_from(value).ok())
        .filter(|&mtu| mtu >= 1280)
        .context("Invalid hosted packet attachment MTU")
}

unsafe extern "C" fn packets_ready(context: *mut c_void, events: u32) {
    if events & (READABLE | WRITABLE) == 0 {
        return;
    }
    let context = unsafe { &*context.cast::<AttachmentContext>() };
    if let Some(wake) = &context.hosted_packet_wake {
        let signal = 1u64.to_ne_bytes();
        loop {
            let result =
                unsafe { libc::write(wake.fd.as_raw_fd(), signal.as_ptr().cast(), signal.len()) };
            if result >= 0
                || std::io::Error::last_os_error().kind() != std::io::ErrorKind::Interrupted
            {
                break;
            }
        }
    }
}

fn attachment<'a>(run: &'a Run, ticket: &str, id: jlong) -> Option<&'a Attachment> {
    if !run.matches(ticket) || !run.ready() {
        return None;
    }
    run.attachment.as_ref().filter(|candidate| {
        let context = &candidate.context;
        context.id == id
            && context.notify.load(Ordering::Acquire)
            && context.hosted_packet_wake.as_ref().is_some_and(|wake| {
                wake.matches_egress(run.network_generation, run.egress_fence_epoch)
            })
    })
}

core_jni! { fn nativeOpenHostedProxyPackets(
    mut env: JNIEnv, _class: JClass, config: JString, ticket: JString, id: jlong, drop_quic: jboolean,
) -> jint {
    let opened = (|| -> Result<jint> {
        let ticket = read(&mut env, &ticket)?;
        let config: serde_json::Value = serde_json::from_str(&read(&mut env, &config)?)?;
        let mtu = configured_mtu(&config)?;
        ensure!(id > 0, "Invalid hosted VPN attachment generation");
        let mut slot = RUN.lock();
        let run = slot.as_mut().filter(|run| run.matches(&ticket) && run.ready())
            .context("VPN run has changed")?;
        // Only the VpnService owner replaces the attachment after it retires the prior reader.
        ensure!(run.attachment.is_none(), "VPN attachment must be retired before opening hosted packets");
        #[cfg(feature = "zerotier")]
        ensure!(run.overlay.is_none(), "Hosted packets require a run without a legacy overlay");
        let plan = tun_address_plan::Plan::read(&config, run.ipv6, tun_address_plan::supported())?;
        let mut context = Box::new(AttachmentContext {
            host: run.host.clone(), id, notify: AtomicBool::new(false),
            hosted_packet_wake: Some(Wake::create(run.network_generation, run.egress_fence_epoch, mtu)?),
            #[cfg(meowz_rusttier_private_trial)]
            private_packets_ready: Arc::new(tokio::sync::Notify::new()),
        });
        let mut flags = 0;
        if config["dns_hijacking"].as_bool().unwrap_or(true) {
            flags |= MEOWZ_ATTACHMENT_DNS_HIJACK;
        }
        if drop_quic != JNI_FALSE {
            flags |= MEOWZ_ATTACHMENT_BLOCK_UDP_443;
        }
        let spec = meowz_attachment_config {
            struct_size: size_of::<meowz_attachment_config>() as u32,
            flags, ipv4: input(&plan.ipv4), ipv6: input(&plan.ipv6), mtu,
            dns_stub_ipv4: plan.dns.octets(), context: (&mut *context as *mut AttachmentContext).cast(),
            on_exit: Some(attach_exit), on_packets_ready: Some(packets_ready),
        };
        let mut handle = ptr::null_mut();
        status(unsafe { meowz_attachment_from_packets(run.engine, &spec, &mut handle) },
            "Open hosted MeowZ packet attachment")?;
        run.attachment = Some(Attachment {
            handle, context,
            #[cfg(meowz_rusttier_private_trial)]
            private_worker: None,
        });
        if unsafe { meowz_attachment_wait_ready(handle, READY_MS) } == OK {
            let attachment = run.attachment.as_ref().context("Hosted packet attachment disappeared")?;
            attachment.context.notify.store(true, Ordering::Release);
            if unsafe { meowz_attachment_wait_ready(handle, 0) } == OK {
                return Ok(0);
            }
        }
        *LAST_ERROR.lock() = output(|buf, cap, needed| unsafe {
            meowz_attachment_error(handle, buf, cap, needed)
        }).ok().filter(|message| !message.is_empty()).unwrap_or_else(|| "Hosted MeowZ attachment did not become ready".into());
        Ok(if run.stop_attachment() { -1 } else { -2 })
    })();
    opened.unwrap_or_else(|error| error_status(Err(error)))
} }

core_jni! { fn nativeDupHostedProxyWakeFd(mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong) -> jint {
    let Ok(ticket) = read(&mut env, &ticket) else { return -1; };
    let slot = RUN.lock();
    let Some(wake) = slot.as_ref().and_then(|run| attachment(run, &ticket, id))
        .and_then(|attached| attached.context.hosted_packet_wake.as_ref()) else { return -1; };
    wake.fd.try_clone().map_or(-1, OwnedFd::into_raw_fd)
} }

core_jni! { fn nativeArmHostedProxyPackets(
    mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong, interests: jint,
) -> jint {
    let Ok(ticket) = read(&mut env, &ticket) else { return -1; };
    if interests < 1 || interests as u32 & !(READABLE | WRITABLE) != 0 { return -1; }
    let slot = RUN.lock();
    let Some(attached) = slot.as_ref().and_then(|run| attachment(run, &ticket, id)) else { return -1; };
    let mut ready = 0;
    if unsafe { meowz_packets_arm(attached.handle, interests as u32, &mut ready) } != OK { return -1; }
    ready as jint
} }

core_jni! { fn nativeSubmitHostedProxyPacket(
    mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong, packet: JByteArray, length: jint,
) -> jint {
    let Ok(ticket) = read(&mut env, &ticket) else { return -1; };
    let length = length as usize;
    let slot = RUN.lock();
    let Some(attached) = slot.as_ref().and_then(|run| attachment(run, &ticket, id)) else { return -1; };
    let Some(wake) = &attached.context.hosted_packet_wake else { return -1; };
    if !(20..=usize::from(wake.mtu)).contains(&length) { return -1; }
    let mut bytes = wake.packet_buffer.lock();
    if env.get_byte_array_region(&packet, 0, &mut bytes[..length]).is_err() { return -1; }
    let view = meowz_packet_view_v1 { data: bytes.as_ptr().cast(), len: length };
    let mut accepted = 0;
    match (unsafe { meowz_packets_submit(attached.handle, &view, 1, &mut accepted) }, accepted) {
        (OK | WOULD_BLOCK, 1) => 1,
        (OK | WOULD_BLOCK, 0) => 0,
        _ => -1,
    }
} }

core_jni! { fn nativeReadHostedProxyPacket(
    mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong, output: JByteArray,
) -> jint {
    let Ok(ticket) = read(&mut env, &ticket) else { return -1; };
    let slot = RUN.lock();
    let Some(attached) = slot.as_ref().and_then(|run| attachment(run, &ticket, id)) else { return -1; };
    let Some(wake) = &attached.context.hosted_packet_wake else { return -1; };
    if !env.get_array_length(&output).is_ok_and(|capacity| capacity >= jint::from(wake.mtu)) { return -1; }
    let mut bytes = wake.packet_buffer.lock();
    let mut packet = meowz_packet_buffer_v1 { data: bytes.as_mut_ptr().cast(), capacity: bytes.len(), len: 0 };
    let mut written = 0;
    match (unsafe { meowz_packets_drain(attached.handle, &mut packet, 1, &mut written) }, written) {
        (OK | WOULD_BLOCK, 1) if (20..=usize::from(wake.mtu)).contains(&packet.len) => {
            env.set_byte_array_region(&output, 0, &bytes[..packet.len]).map_or(-1, |_| packet.len as jint)
        }
        (OK | WOULD_BLOCK, 0) => 0,
        _ => -1,
    }
} }

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn hosted_mtu_uses_legacy_default_and_preserves_valid_sizes() {
        assert_eq!(configured_mtu(&json!({})).unwrap(), 1500);
        for mtu in [1280, 1400, 1500, 4096, 65535] {
            assert_eq!(
                configured_mtu(&json!({"hosted_packet_mtu": mtu})).unwrap(),
                mtu
            );
        }
    }

    #[test]
    fn invalid_hosted_mtu_cannot_overflow_the_attachment_buffer() {
        for value in [
            json!(1279),
            json!(-1),
            json!(65536),
            json!("1500"),
            json!(null),
        ] {
            assert!(configured_mtu(&json!({"hosted_packet_mtu": value})).is_err());
        }
    }

    #[test]
    fn dns_only_advance_keeps_hosted_packet_wake_valid() {
        let wake_net = 2u64;
        let wake_fence = 10u64;
        let mut run_fence = wake_fence;

        advance_egress_fence_for_availability(&mut run_fence, true);
        assert_eq!(run_fence, wake_fence);
        assert!(wake_matches_run(wake_net, wake_fence, wake_net, run_fence));
    }

    #[test]
    fn offline_fence_and_egress_reset_invalidate_hosted_packet_wake() {
        let wake_net = 2u64;
        let wake_fence = 10u64;
        let mut run_fence = wake_fence;

        advance_egress_fence_for_availability(&mut run_fence, false);
        assert_eq!(run_fence, wake_fence + 1);
        assert!(!wake_matches_run(wake_net, wake_fence, wake_net, run_fence));

        // Even a same-generation outbound reset advances the fence.
        let mut reset_fence = wake_fence;
        reset_fence = reset_fence.wrapping_add(1);
        assert!(!wake_matches_run(
            wake_net,
            wake_fence,
            wake_net,
            reset_fence
        ));
        // A network generation advance also invalidates even if fence matched.
        assert!(!wake_matches_run(
            wake_net,
            wake_fence,
            wake_net + 1,
            wake_fence
        ));
    }
}
