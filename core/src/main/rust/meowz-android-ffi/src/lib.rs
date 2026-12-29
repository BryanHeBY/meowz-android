//! Android JNI adapter for the versioned MeowZ release C ABI.

macro_rules! core_jni {
    (fn $name:ident($($args:tt)*) $(-> $result:ty)? $body:block) => {
        #[allow(non_snake_case)]
        #[export_name = concat!("Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_", stringify!($name))]
        pub extern "system" fn $name($($args)*) $(-> $result)? $body
    }
}

mod attachment_backend;
mod captive_portal;
mod configuration_override;
mod diagnostics;
mod dns_override;
mod fallback_geoip;
mod ffi;
mod history;
mod host;
mod hosted_proxy_packets;
mod ip_info;
mod live_dns;
mod log_level;
mod logging;
mod nameserver_policy_override;
#[cfg(feature = "zerotier")]
mod overlay;
mod owner;
#[cfg(meowz_rusttier_private_trial)]
mod private_trial_android;
mod probe_ffi;
mod profile;
mod tun_address_plan;

use anyhow::{bail, ensure, Context, Result};
use dns_override::{DnsIssue, DnsUpstreams};
use ffi::*;
use jni::{
    objects::{JClass, JObject, JString},
    sys::{jboolean, jint, jlong, jstring, JNI_ERR, JNI_FALSE, JNI_VERSION_1_6},
    JNIEnv,
};
use parking_lot::Mutex;
use serde_yaml::Value;
use std::{
    ffi::{c_void, CStr},
    io::{Read, Write},
    net::{Ipv4Addr, SocketAddr, TcpStream},
    path::Path,
    ptr,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, OnceLock,
    },
    time::{Duration, Instant},
};
use subtle::ConstantTimeEq;

const READY_MS: u32 = 15_000;
const STOP_MS: u32 = 3_000;

static HOME_DIR: Mutex<Option<String>> = Mutex::new(None);
static RUN: Mutex<Option<Run>> = Mutex::new(None);
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

pub(crate) fn runtime() -> &'static tokio::runtime::Runtime {
    static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("meowz-android")
            .build()
            .expect("start Android callback runtime")
    })
}

fn read(env: &mut JNIEnv, value: &JString) -> jni::errors::Result<String> {
    env.get_string(value).map(Into::into)
}

fn string(env: &JNIEnv, value: impl AsRef<str>) -> jstring {
    env.new_string(value)
        .map_or(ptr::null_mut(), |s| s.into_raw())
}

fn error_status(result: Result<()>) -> jint {
    result.map_or_else(
        |error| {
            *LAST_ERROR.lock() = error.to_string();
            -1
        },
        |()| 0,
    )
}

fn home() -> Result<String> {
    HOME_DIR
        .lock()
        .clone()
        .context("Android data directory is unavailable")
}

#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm: *mut jni::sys::JavaVM, _reserved: *mut c_void) -> jint {
    let capabilities = MEOWZ_CAP_FD
        | MEOWZ_CAP_CONFIG_DIAGNOSTICS
        | MEOWZ_CAP_DNS_UPDATE
        | MEOWZ_CAP_RAW_DNS
        | MEOWZ_CAP_HISTORY
        | MEOWZ_CAP_NETWORK_EVENTS
        | MEOWZ_CAP_CONNECTION_OWNER
        | MEOWZ_CAP_DASHBOARD_CONTROLLER
        | MEOWZ_CAP_DNS_VALIDATION
        | MEOWZ_CAP_RUNTIME_PROBES;
    let compatible = unsafe {
        meowz_abi_version() >> 16 == 1
            && meowz_capabilities() & u64::from(capabilities) == u64::from(capabilities)
    };
    #[cfg(feature = "zerotier")]
    let compatible = compatible && overlay::api().is_some();
    if compatible {
        JNI_VERSION_1_6
    } else {
        JNI_ERR
    }
}

struct Run {
    engine: *mut meowz_engine,
    host: Arc<host::Host>,
    credential: String,
    port: u16,
    started: bool,
    published: bool,
    ipv6: bool,
    attachment: Option<Attachment>,
    #[cfg(feature = "zerotier")]
    overlay: Option<overlay::Node>,
    dns: live_dns::Dns,
    dns_generation: u64,
    network_generation: u64,
    egress_fence_epoch: u64,
    data_dir: String,
    stats: Option<(Instant, i64, i64)>,
}

// The Android control lane holds RUN for all engine/attachment operations.
// Native callbacks only use their retained contexts and never lock RUN.
unsafe impl Send for Run {}

impl Run {
    fn matches(&self, ticket: &str) -> bool {
        let raw = ticket.strip_prefix("Bearer ").unwrap_or(ticket);
        bool::from(raw.as_bytes().ct_eq(self.credential.as_bytes()))
    }

    fn ready(&self) -> bool {
        self.published && unsafe { meowz_engine_wait_ready(self.engine, 0) } == OK
    }

    fn stop_attachment(&mut self) -> bool {
        let Some(attachment) = self.attachment.as_mut() else {
            return true;
        };
        attachment.context.notify.store(false, Ordering::Release);
        #[cfg(meowz_rusttier_private_trial)]
        if let Some(worker) = attachment.private_worker.as_mut() {
            if !worker.retire(Duration::from_millis(u64::from(STOP_MS))) {
                // Retain the C attachment/context while Worker could hold it.
                return false;
            }
            attachment.private_worker = None;
        }
        #[cfg(feature = "zerotier")]
        if let Some(node) = &self.overlay {
            node.invalidate_direct();
        }
        let retired = unsafe {
            meowz_attachment_request_stop(attachment.handle) == OK
                && meowz_attachment_wait_stopped(attachment.handle, STOP_MS) != TIMEOUT
                && meowz_attachment_destroy(attachment.handle) == OK
        };
        if retired {
            self.attachment = None;
        }
        retired
    }

    fn stop(&mut self) -> bool {
        if !self.stop_attachment() {
            return false;
        }
        #[cfg(feature = "zerotier")]
        if self.overlay.as_mut().is_some_and(|node| !node.destroy()) {
            return false;
        }
        #[cfg(feature = "zerotier")]
        {
            self.overlay = None;
        }
        let code = unsafe { meowz_engine_request_stop(self.engine) };
        if code != OK {
            return false;
        }
        if self.started && unsafe { meowz_engine_wait_stopped(self.engine, STOP_MS) } == TIMEOUT {
            return false;
        }
        unsafe { meowz_engine_destroy(self.engine) == OK }
    }

    fn controller(&self, method: &str, path: &str) -> Result<String> {
        let mut socket = TcpStream::connect_timeout(
            &SocketAddr::from((Ipv4Addr::LOCALHOST, self.port)),
            Duration::from_millis(400),
        )?;
        socket.set_read_timeout(Some(Duration::from_millis(750)))?;
        socket.set_write_timeout(Some(Duration::from_millis(750)))?;
        write!(socket, "{method} {path} HTTP/1.0\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {}\r\nConnection: close\r\n\r\n", self.credential)?;
        let mut response = String::new();
        socket.take(8 * 1024 * 1024).read_to_string(&mut response)?;
        let (head, body) = response
            .split_once("\r\n\r\n")
            .context("Incomplete controller response")?;
        ensure!(
            head.split_whitespace()
                .nth(1)
                .is_some_and(|code| code.starts_with('2')),
            "MeowZ controller request failed"
        );
        Ok(body.to_owned())
    }

    fn traffic(&mut self) -> (i64, i64) {
        if let Some((instant, upload, download)) = self.stats {
            if instant.elapsed() < Duration::from_millis(500) {
                return (upload, download);
            }
        }
        let counters = self
            .controller("GET", "/connections")
            .and_then(|json| Ok(serde_json::from_str::<serde_json::Value>(&json)?));
        if let Ok(json) = counters {
            let upload = json["uploadTotal"].as_i64().unwrap_or_default();
            let download = json["downloadTotal"].as_i64().unwrap_or_default();
            self.stats = Some((Instant::now(), upload, download));
        }
        self.stats
            .map_or((0, 0), |(_, upload, download)| (upload, download))
    }
}

struct Attachment {
    handle: *mut meowz_attachment,
    context: Box<AttachmentContext>,
    #[cfg(meowz_rusttier_private_trial)]
    private_worker: Option<private_trial_android::LiveWorker>,
}

struct AttachmentContext {
    hosted_packet_wake: Option<hosted_proxy_packets::Wake>,
    #[cfg(meowz_rusttier_private_trial)]
    private_packets_ready: Arc<tokio::sync::Notify>,
    host: Arc<host::Host>,
    id: i64,
    notify: AtomicBool,
}

unsafe extern "C" fn attach_exit(context: *mut c_void, code: meowz_status) {
    let attachment = unsafe { &*context.cast::<AttachmentContext>() };
    if attachment.notify.swap(false, Ordering::AcqRel) {
        attachment.host.tun_exit(attachment.id, code);
    }
}

struct StartOptions {
    dashboard_addr: String,
    dashboard_secret: String,
    route_mode: String,
    profile_id: i64,
    credential: String,
    source_dns_requires_builtin: bool,
    transition: i64,
    recovery: bool,
}

fn start(options: StartOptions, mut dns: live_dns::Dns, host: Arc<host::Host>) -> Result<u16> {
    let mut slot = RUN.lock();
    ensure!(slot.is_none(), "MeowZ is already running or still stopping");
    let home = home()?;
    let source = std::fs::read_to_string(Path::new(&home).join("config.yaml"))?;
    let ((mut yaml, profile_dns), ipv6) = profile::parse_on_stack(&source, |source| {
        let prepared = profile::prepare(source, &dns.mode, &dns.policy)?;
        let ipv6 = prepared
            .0
            .get("ipv6")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        Ok::<_, anyhow::Error>((prepared, ipv6))
    })??;
    if !options.route_mode.is_empty() {
        ensure!(
            matches!(options.route_mode.as_str(), "rule" | "global" | "direct"),
            "Invalid route mode"
        );
        yaml.insert("mode".into(), options.route_mode.into());
    }
    // Legacy Android always asks the platform owner lookup in strict mode.
    if yaml.get("find-process-mode").is_none_or(|value| {
        value
            .as_str()
            .is_some_and(|mode| mode.eq_ignore_ascii_case("strict"))
    }) {
        yaml.insert("find-process-mode".into(), "always".into());
    }
    dns.captive_portal.apply_rules(&mut yaml);
    if let Some(block) = yaml.get_mut("dns").and_then(Value::as_mapping_mut) {
        dns.captive_portal.apply_dns(block);
    }
    dns.profile_dns = profile_dns;
    dns.source_dns_requires_builtin = options.source_dns_requires_builtin;
    dns.profile_id = options.profile_id;
    if dns.source_dns_requires_builtin && dns.mode != DnsUpstreams::Builtin {
        bail!(DnsIssue::ResolverRejected);
    }
    dns.geoip = dns.reader_for_start(options.transition, options.recovery)?;
    let dashboard = options.dashboard_addr.parse::<SocketAddr>()?;
    ensure!(
        dashboard.ip() == Ipv4Addr::LOCALHOST,
        "Dashboard must bind to IPv4 loopback"
    );
    let secret = yaml
        .get("secret")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .unwrap_or(&options.dashboard_secret)
        .to_owned();
    dns.applied_block = yaml
        .get("dns")
        .and_then(Value::as_mapping)
        .cloned()
        .unwrap_or_default();
    let yaml = profile::parse_on_stack("", |_| serde_yaml::to_string(&yaml))??;
    let mut handle = ptr::null_mut();
    let config = meowz_engine_config {
        struct_size: size_of::<meowz_engine_config>() as u32,
        flags: MEOWZ_ENGINE_CONTROLLER,
        yaml: input(&yaml),
        data_dir: input(&home),
        credential: input(&options.credential),
        controller_port: 0,
        context: host::Host::context(&host),
        protect: Some(host::protect),
        dns_start: Some(host::start_hostname),
        dns_cancel: None,
    };
    status(
        unsafe { meowz_engine_create(&config, &mut handle) },
        "Create engine",
    )?;
    let mut run = Run {
        engine: handle,
        host,
        credential: options.credential,
        port: 0,
        started: false,
        published: false,
        ipv6,
        attachment: None,
        #[cfg(feature = "zerotier")]
        overlay: None,
        dns,
        dns_generation: 0,
        network_generation: 0,
        egress_fence_epoch: 0,
        data_dir: home,
        stats: None,
    };
    run.host.install_owner_lookup();
    let ready = (|| {
        status(
            unsafe {
                meowz_engine_set_dashboard_controller(handle, dashboard.port(), input(&secret))
            },
            "Configure dashboard",
        )?;
        status(
            unsafe { meowz_engine_set_connection_owner_lookup(handle, Some(host::owner)) },
            "Configure app owner lookup",
        )?;
        status(
            unsafe { meowz_engine_set_raw_dns(handle, Some(host::start_raw_dns), None) },
            "Configure raw system DNS",
        )?;
        status(
            unsafe {
                meowz_engine_set_dns_validation(
                    handle,
                    profile::dns_flags(&run.dns.mode, &run.dns.policy),
                    run.dns
                        .geoip
                        .as_ref()
                        .map_or(ptr::null(), |reader| reader.as_ptr()),
                )
            },
            "Configure DNS admission",
        )?;
        history::apply_context(&run);
        status(unsafe { meowz_engine_start(handle) }, "Start engine")?;
        run.started = true;
        let ready = unsafe { meowz_engine_wait_ready(handle, READY_MS) };
        if ready != OK {
            if [
                MEOWZ_DNS_GEOIP_UNAVAILABLE,
                MEOWZ_DNS_PROXY_UNAVAILABLE,
                MEOWZ_DNS_PROXY_UDP_UNSUPPORTED,
            ]
            .contains(&(ready as u32))
            {
                bail!(profile::dns_error(ready));
            }
            let message =
                output(|buf, cap, needed| unsafe { meowz_engine_error(handle, buf, cap, needed) })
                    .unwrap_or_default();
            ensure!(
                !message.is_empty(),
                "Engine startup failed (MeowZ status {ready})"
            );
            bail!("{message}");
        }
        status(
            unsafe { meowz_engine_get_controller_port(handle, &mut run.port) },
            "Get app controller port",
        )?;
        run.published = true;
        Ok(run.port)
    })();
    if ready.is_ok() || !run.stop() {
        *slot = Some(run);
    } else {
        owner::clear();
    }
    ready
}

core_jni! { fn nativeInit(_env: JNIEnv, _class: JClass) { logging::init_android_logger(); } }

core_jni! { fn nativeSetHomeDir(mut env: JNIEnv, _class: JClass, dir: JString) {
    if let Ok(dir) = read(&mut env, &dir) { *HOME_DIR.lock() = Some(dir); }
} }

core_jni! {
    fn nativeStartEngine(
        env: JNIEnv, class: JClass, service: JObject, addr: JString, dashboard_secret: JString,
        mode: JString, dns: JString, profile_id: jlong, capability: JString,
        source_dns_requires_builtin: jboolean, nameserver_policy: JString,
        transition: jlong, recovery: jboolean,
    ) -> jint {
        nativeStartEngineWithPortal(env, class, service, addr, dashboard_secret, mode, dns,
            profile_id, capability, source_dns_requires_builtin, nameserver_policy,
            transition, recovery, JString::default())
    }
}

core_jni! {
    fn nativeStartEngineWithPortal(
        mut env: JNIEnv, _class: JClass, service: JObject, addr: JString, dashboard_secret: JString,
        mode: JString, dns: JString, profile_id: jlong, capability: JString,
        source_dns_requires_builtin: jboolean, nameserver_policy: JString,
        transition: jlong, recovery: jboolean, captive_portal: JString,
    ) -> jint {
        let result = (|| {
            let options = StartOptions {
                dashboard_addr: read(&mut env, &addr)?,
                dashboard_secret: read(&mut env, &dashboard_secret)?,
                route_mode: read(&mut env, &mode)?,
                profile_id,
                credential: read(&mut env, &capability)?,
                source_dns_requires_builtin: source_dns_requires_builtin != JNI_FALSE,
                transition,
                recovery: recovery != JNI_FALSE,
            };
            let mut dns = live_dns::Dns::decode(&read(&mut env, &dns)?, &read(&mut env, &nameserver_policy)?, profile_id)?;
            if !captive_portal.is_null() {
                dns.captive_portal = captive_portal::CaptivePortal::decode(&read(&mut env, &captive_portal)?);
            }
            let host = host::Host::new(&env, &service)?;
            start(options, dns, host)
        })();
        match result {
            Ok(port) => i32::from(port),
            Err(error) => error_status(Err(error)),
        }
    }
}

core_jni! { fn nativeStopEngine(mut env: JNIEnv, _class: JClass, ticket: JString) -> jboolean {
    let Ok(ticket) = read(&mut env, &ticket) else { return JNI_FALSE; };
    let mut slot = RUN.lock();
    let Some(run) = slot.as_mut() else { return 1; };
    if (run.published || !ticket.is_empty()) && !run.matches(&ticket) { return JNI_FALSE; }
    if !run.stop() { return JNI_FALSE; }
    *slot = None;
    owner::clear();
    1
} }

core_jni! { fn nativeTunAddressPlanSupported(_env: JNIEnv, _class: JObject) -> jboolean {
    jboolean::from(tun_address_plan::supported())
} }

core_jni! { fn nativeTunIpv6(_env: JNIEnv, _class: JClass) -> jboolean {
    jboolean::from(RUN.lock().as_ref().is_some_and(|run| run.published && run.ipv6))
} }

core_jni! { fn nativeIsRunning(_env: JNIEnv, _class: JClass) -> jboolean {
    jboolean::from(RUN.lock().as_ref().is_some_and(Run::ready))
} }

core_jni! { fn nativeVersion(env: JNIEnv, _class: JClass) -> jstring {
    let value = unsafe { CStr::from_ptr(meowz_native_version()) };
    string(&env, value.to_string_lossy())
} }

core_jni! { fn nativeGetLastError(env: JNIEnv, _class: JClass) -> jstring {
    string(&env, &*LAST_ERROR.lock())
} }

core_jni! { fn nativeGetUploadTraffic(_env: JNIEnv, _class: JClass) -> jlong {
    RUN.lock().as_mut().map_or(0, |run| run.traffic().0)
} }

core_jni! { fn nativeGetDownloadTraffic(_env: JNIEnv, _class: JClass) -> jlong {
    RUN.lock().as_mut().map_or(0, |run| run.traffic().1)
} }

core_jni! { fn nativeValidateProfileStructure(mut env: JNIEnv, _class: JClass, yaml: JString) -> jint {
    error_status((|| {
        let yaml = read(&mut env, &yaml)?;
        let stripped = profile::parse_on_stack(&yaml, |yaml| serde_yaml::to_string(&profile::prepare(yaml, &DnsUpstreams::Builtin, &Default::default())?.0).map_err(anyhow::Error::from))??;
        profile::validate(&stripped, "", MEOWZ_CONFIG_STRUCTURE_ONLY, None)
    })())
} }

core_jni! { fn nativeValidateConfig(mut env: JNIEnv, _class: JClass, yaml: JString, dns: JString, policy: JString) -> jint {
    error_status((|| {
        let yaml = read(&mut env, &yaml)?;
        let dns = live_dns::Dns::decode_unscoped(&read(&mut env, &dns)?, &read(&mut env, &policy)?)?;
        let prepared = profile::parse_on_stack(&yaml, |yaml| {
            anyhow::Ok(serde_yaml::to_string(&profile::prepare(yaml, &dns.mode, &dns.policy)?.0)?)
        })??;
        profile::validate(&prepared, &home()?, profile::dns_flags(&dns.mode, &dns.policy), None)
    })())
} }

core_jni! { fn nativeAdvanceDirectDnsForRun(mut env: JNIEnv, _class: JClass, ticket: JString, revision: jlong, available: jboolean) -> jboolean {
    let Ok(ticket) = read(&mut env, &ticket) else { return JNI_FALSE; };
    let Ok(revision) = u64::try_from(revision) else { return JNI_FALSE; };
    let mut slot = RUN.lock();
    let Some(run) = slot.as_mut().filter(|run| run.ready() && run.matches(&ticket)) else { return JNI_FALSE; };
    if unsafe { meowz_engine_set_network_generation(run.engine, revision) } != OK { return JNI_FALSE; }
    run.dns_generation = revision;
    hosted_proxy_packets::advance_egress_fence_for_availability(
        &mut run.egress_fence_epoch,
        available != JNI_FALSE,
    );
    #[cfg(meowz_rusttier_private_trial)]
    if available == JNI_FALSE {
        if let Some(worker) = run.attachment.as_ref().and_then(|a|a.private_worker.as_ref()) {
            worker.fence();
        }
    }
    #[cfg(feature = "zerotier")]
    if let Some(node) = &run.overlay { node.advance_dns(revision); }
    1
} }

fn reset_outbound_for_run(
    ticket: &str,
    expected_revision: Option<u64>,
    network: &str,
    _local_cidrs: &str,
) -> bool {
    let mut slot = RUN.lock();
    let Some(run) = slot
        .as_mut()
        .filter(|run| run.ready() && run.matches(ticket))
    else {
        return false;
    };
    let generation = run.dns_generation;
    // The DNS publication and outbound reset are separate JNI calls. Another
    // run or revision must not be mistaken for the caller's completed reset.
    if expected_revision.is_some_and(|revision| revision != generation)
        || unsafe { meowz_engine_network_changed(run.engine, generation) } != OK
    {
        return false;
    }
    run.network_generation = generation;
    run.egress_fence_epoch = run.egress_fence_epoch.wrapping_add(1);
    #[cfg(meowz_rusttier_private_trial)]
    if let Some(worker) = run
        .attachment
        .as_ref()
        .and_then(|a| a.private_worker.as_ref())
    {
        worker.fence();
    }
    #[cfg(feature = "zerotier")]
    if let Some(node) = &mut run.overlay {
        node.network_changed(generation, _local_cidrs);
    }
    history::set_label(network);
    history::apply_context(run);
    true
}

// Retain the existing void JNI export for older Android callers.
core_jni! { fn nativeResetOutboundForRun(mut env: JNIEnv, _class: JClass, ticket: JString, network: JString, local_cidrs: JString) {
    let (Ok(ticket), Ok(network), Ok(local_cidrs)) =
        (read(&mut env, &ticket), read(&mut env, &network), read(&mut env, &local_cidrs)) else { return; };
    reset_outbound_for_run(&ticket, None, &network, &local_cidrs);
} }

core_jni! { fn nativeResetOutboundForRunChecked(mut env: JNIEnv, _class: JClass, ticket: JString, revision: jlong, network: JString, local_cidrs: JString) -> jboolean {
    let (Ok(ticket), Ok(revision), Ok(network), Ok(local_cidrs)) =
        (read(&mut env, &ticket), u64::try_from(revision), read(&mut env, &network), read(&mut env, &local_cidrs))
        else { return JNI_FALSE; };
    if reset_outbound_for_run(&ticket, Some(revision), &network, &local_cidrs) { 1 } else { JNI_FALSE }
} }

core_jni! { fn nativeOverrideMixedPort(mut env: JNIEnv, _class: JClass, yaml: JString, port: jint) -> jstring {
    let Ok(yaml) = read(&mut env, &yaml) else { return ptr::null_mut(); };
    let result = profile::parse_on_stack(&yaml, |yaml| {
        profile::apply_mixed_override(yaml, u16::try_from(port)?)
    });
    match result {
        Ok(Ok(value)) => env.new_string(value).map_or(ptr::null_mut(), |value| value.into_raw()),
        _ => ptr::null_mut(),
    }
} }

core_jni! { fn nativeStartTun2Socks(
    mut env: JNIEnv, _class: JClass, service: JObject, fd: jint, _dns_port: jint, root: JString,
    overlay: JString, block_udp_443: jboolean, ticket: JString, id: jlong,
) -> jint {
    let result = (|| -> Result<jint> {
        let ticket = read(&mut env, &ticket)?;
        let _root = read(&mut env, &root)?;
        let overlay = read(&mut env, &overlay)?;
        let config = serde_json::from_str::<serde_json::Value>(&overlay)?;
        let backend = attachment_backend::parse(&config)?;
        #[cfg(not(meowz_rusttier_private_trial))]
        anyhow::ensure!(backend == attachment_backend::RequestedBackend::Incumbent,
            "RustTier private attachment owner is not registered");
        let mut slot = RUN.lock();
        let run = slot.as_mut().filter(|run| run.ready() && run.matches(&ticket)).context("VPN run has changed")?;
        let plan = tun_address_plan::Plan::read(&config, run.ipv6, tun_address_plan::supported())?;
        #[cfg(meowz_rusttier_private_trial)]
        let rusttier = if backend == attachment_backend::RequestedBackend::RustTierOne {
            #[cfg(feature = "zerotier")]
            anyhow::ensure!(run.overlay.is_none(), "Cannot reuse a legacy overlay run for the RustTier trial");
            let private_plan = config.get("rusttier_private_plan")
                .context("Missing RustTier private owner envelope")?;
            Some(private_trial_android::prepare(&mut env, &service, &ticket, id, private_plan, &plan)?)
        } else { None };
        #[cfg(not(meowz_rusttier_private_trial))]
        let _ = service;

        if !run.stop_attachment() { return Ok(-2); }
        let mut context = Box::new(AttachmentContext {
            host: run.host.clone(), id, notify: AtomicBool::new(false), hosted_packet_wake: None,
            #[cfg(meowz_rusttier_private_trial)]
            private_packets_ready: Arc::new(tokio::sync::Notify::new()),
        });
        let hijack = config["dns_hijacking"].as_bool().unwrap_or(true);
        let mut flags = 0;
        if hijack { flags |= MEOWZ_ATTACHMENT_DNS_HIJACK; }
        if block_udp_443 != JNI_FALSE { flags |= MEOWZ_ATTACHMENT_BLOCK_UDP_443; }
        #[cfg(meowz_rusttier_private_trial)]
        let notify_packets = rusttier.as_ref().map(|_| private_trial_android::packets_ready
            as unsafe extern "C" fn(*mut c_void,u32));
        #[cfg(not(meowz_rusttier_private_trial))]
        let notify_packets = None;
        let spec = meowz_attachment_config {
            struct_size: size_of::<meowz_attachment_config>() as u32,
            flags, ipv4: input(&plan.ipv4),
            ipv6: input(&plan.ipv6),
            mtu: 1500, dns_stub_ipv4: plan.dns.octets(),
            context: (&mut *context as *mut AttachmentContext).cast(),
            on_exit: Some(attach_exit), on_packets_ready: notify_packets,
        };
        #[cfg(meowz_rusttier_private_trial)]
        if let Some(prepared) = rusttier {
            return private_trial_android::attach(run, fd, &spec, context, prepared);
        }
        let mut handle = ptr::null_mut();
        #[cfg(feature = "zerotier")]
        overlay::prepare(run, &_root, config)?;
        let code = unsafe {
            #[cfg(feature = "zerotier")]
            if let Some(node) = &run.overlay { node.attach(run.engine, fd, &spec, &mut handle) }
            else { meowz_attachment_from_fd(run.engine, fd, &spec, &mut handle) }
            #[cfg(not(feature = "zerotier"))]
            meowz_attachment_from_fd(run.engine, fd, &spec, &mut handle)
        };
        status(code, "Attach VPN interface")?;
        run.attachment = Some(Attachment {
            handle, context,
            #[cfg(meowz_rusttier_private_trial)]
            private_worker: None,
        });
        let code = unsafe { meowz_attachment_wait_ready(handle, READY_MS) };
        if code != OK {
            *LAST_ERROR.lock() = output(|buf, cap, needed| unsafe {
                meowz_attachment_error(handle, buf, cap, needed)
            }).ok().filter(|s| !s.is_empty()).unwrap_or_else(|| format!("TUN attach failed (MeowZ status {code})"));
            return Ok(if run.stop_attachment() { -1 } else { -2 });
        }
        let attached = run.attachment.as_ref().expect("installed attachment");
        attached.context.notify.store(true, Ordering::Release);
        if unsafe { meowz_attachment_wait_ready(handle, 0) } != OK {
            *LAST_ERROR.lock() = "TUN worker exited during startup".into();
            return Ok(if run.stop_attachment() { -1 } else { -2 });
        }
        Ok(0)
    })();
    result.unwrap_or_else(|error| error_status(Err(error)))
} }

core_jni! { fn nativeStopTun2Socks(mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong) -> jboolean {
    let Ok(ticket) = read(&mut env, &ticket) else { return JNI_FALSE; };
    let mut slot = RUN.lock();
    let Some(run) = slot.as_mut().filter(|run| run.matches(&ticket)) else { return JNI_FALSE; };
    if run.attachment.as_ref().is_none_or(|attachment| attachment.context.id == id) {
        return jboolean::from(run.stop_attachment());
    }
    JNI_FALSE
} }

core_jni! { fn nativeProfileMixedCapability(_env: JNIEnv, _class: JClass) -> jint {
    profile::profile_mixed_capability() as jint
} }

core_jni! { fn nativeMixedListenerStatus(mut env: JNIEnv, _class: JClass, ticket: JString) -> jstring {
    type Query = unsafe extern "C" fn(*const meowz_attachment, *mut std::ffi::c_char, usize, *mut usize) -> meowz_status;
    static QUERY: std::sync::OnceLock<Option<Query>> = std::sync::OnceLock::new();
    let Some(query) = QUERY.get_or_init(|| unsafe {
        // Resolve the additive ABI from the already linked engine. Keep the
        // v1 Android/Core and desktop host builds on their existing contract.
        let library = libc::dlopen(c"libmeowz_ffi.so".as_ptr(), libc::RTLD_NOW | libc::RTLD_NOLOAD);
        if library.is_null() { return None; }
        let function = libc::dlsym(library, c"meowz_attachment_mixed_status".as_ptr());
        let query = (!function.is_null()).then(|| std::mem::transmute::<*mut c_void, Query>(function));
        libc::dlclose(library);
        query
    }).as_ref() else { return ptr::null_mut(); };
    let Ok(ticket) = read(&mut env, &ticket) else { return ptr::null_mut(); };
    let Some(slot) = RUN.try_lock() else { return ptr::null_mut(); };
    let Some(attachment) = slot.as_ref().filter(|run| run.matches(&ticket))
        .and_then(|run| run.attachment.as_ref())
        .filter(|attachment| attachment.context.notify.load(Ordering::Acquire))
    else { return ptr::null_mut(); };
    let Ok(text) = output(|buffer, size, required| unsafe {
        query(attachment.handle, buffer, size, required)
    }) else { return ptr::null_mut(); };
    env.new_string(text).map_or(ptr::null_mut(), |value| value.into_raw())
} }

core_jni! { fn nativeOwnsTunAttachment(mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong) -> jboolean {
    let Ok(ticket) = read(&mut env, &ticket) else { return JNI_FALSE; };
    jboolean::from(RUN.lock().as_ref().filter(|run| run.matches(&ticket))
        .and_then(|run| run.attachment.as_ref())
        .is_some_and(|attachment| attachment.context.id == id && attachment.context.notify.load(Ordering::Acquire)))
} }

// Explicit packaged capability, never evidence that an attachment is active.
#[cfg(meowz_rusttier_private_trial)]
#[no_mangle]
pub extern "C" fn meowz_android_rusttier_private_trial_abi_v1() -> u32 {
    1
}

core_jni! { fn nativeRustTierPrivateTrialAbi(_env: JNIEnv, _class: JClass) -> jint {
    i32::from(cfg!(meowz_rusttier_private_trial))
} }

core_jni! { fn nativeRustTierPrivateCommand(
    mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong, selection: jlong,
    physical: jlong, request: JString,
) -> jstring {
    #[cfg(meowz_rusttier_private_trial)]
    {
        let parse_error = || serde_json::json!({"ok":false,"error":"invalid_request"}).to_string();
        let denied = || serde_json::json!({"ok":false,"error":"stale_owner"}).to_string();
        let Ok(ticket) = read(&mut env, &ticket) else { return ptr::null_mut(); };
        let Ok(request) = read(&mut env, &request) else { return string(&env,parse_error()); };
        let Ok(selection) = u64::try_from(selection) else { return string(&env,denied()); };
        // Binder reports the logical Kotlin network epoch. Convert once
        // in OwnerTags; the actor matches against its exact SDK wire socket.
        let Ok(owner) = private_trial_android::UiOwnerTags::new(id,selection,physical) else {
            return string(&env,denied());
        };
        let mailbox = {
            let run = RUN.lock();
            run.as_ref().filter(|r|r.matches(&ticket)&&r.ready())
                .and_then(|r|r.attachment.as_ref())
                .filter(|a|a.context.id==id && a.context.notify.load(Ordering::Acquire))
                .and_then(|a|a.private_worker.as_ref()).map(|w|w.mailbox())
        };
        let Some(mailbox) = mailbox else { return string(&env,denied()); };
        let actual = private_trial_android::command(mailbox,owner,&request);
        let run=RUN.lock();
        if !run.as_ref().filter(|r|r.matches(&ticket)&&r.ready())
            .and_then(|r|r.attachment.as_ref())
            .is_some_and(|a|a.context.id==id && a.context.notify.load(Ordering::Acquire) && a.private_worker.is_some()) {
            return string(&env,denied());
        }
        return string(&env,actual.to_string());
    }
    #[cfg(not(meowz_rusttier_private_trial))]
    {
        let _=(&mut env,ticket,id,selection,physical,request);
        ptr::null_mut()
    }
} }

core_jni! { fn nativeRustTierPrivateSnapshot(
    mut env: JNIEnv, _class: JClass, ticket: JString, id: jlong, observe: jboolean
) -> jstring {
    #[cfg(meowz_rusttier_private_trial)]
    {
        let Ok(ticket) = read(&mut env, &ticket) else { return ptr::null_mut(); };
        let mailbox = {
            let run=RUN.lock();
            run.as_ref().filter(|r|r.matches(&ticket)&&r.ready())
                .and_then(|r|r.attachment.as_ref())
                .filter(|a|a.context.id==id && a.context.notify.load(Ordering::Acquire))
                .and_then(|a|a.private_worker.as_ref()).map(|w|w.mailbox())
        };
        let Some(mailbox)=mailbox else { return ptr::null_mut(); };
        let Ok(actual)=private_trial_android::read_snapshot(mailbox,observe!=JNI_FALSE) else {
            return ptr::null_mut();
        };
        let run=RUN.lock();
        if !run.as_ref().filter(|r|r.matches(&ticket)&&r.ready())
            .and_then(|r|r.attachment.as_ref())
            .is_some_and(|a|a.context.id==id && a.context.notify.load(Ordering::Acquire) && a.private_worker.is_some()) {
            return ptr::null_mut();
        }
        return string(&env,actual.to_string());
    }
    #[cfg(not(meowz_rusttier_private_trial))]
    {
        let _=(&mut env,ticket,id,observe);
        ptr::null_mut()
    }
} }
