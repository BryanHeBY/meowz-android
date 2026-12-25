mod direct;

use crate::{ffi::*, host, read, string, Run, RUN};
use anyhow::{ensure, Context, Result};
use jni::{
    objects::{JByteArray, JClass, JString},
    sys::{jboolean, jint, jstring, JNI_FALSE},
    JNIEnv,
};
use serde_json::{json, Value};
use std::{
    ffi::c_void,
    ptr,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
};
use tokio::{
    sync::{mpsc, watch},
    task::JoinHandle,
};

pub fn api() -> Option<&'static meowz_zerotier_api_v1_table> {
    let table = unsafe { meowz_zerotier_api_v1() };
    if table.is_null()
        || unsafe { table.cast::<u32>().read() } < size_of::<meowz_zerotier_api_v1_table>() as u32
    {
        return None;
    }
    let table = unsafe { &*table };
    (table.create.is_some()
        && table.attach_fd.is_some()
        && table.get_status.is_some()
        && table.update.is_some()
        && table.destroy.is_some()
        && table.network_changed_with_routes.is_some()
        && table.set_direct_handler.is_some()
        && table.direct_reply.is_some()
        && table.validate_moon.is_some())
    .then_some(table)
}

fn full() -> &'static meowz_zerotier_api_v1_table {
    api().expect("negotiated Android Full ABI")
}

struct ContextData {
    host: Arc<host::Host>,
    direct: mpsc::Sender<direct::Packet>,
    reset: watch::Sender<u64>,
    dns_generation: Arc<AtomicU64>,
}

pub(crate) struct Node {
    handle: *mut meowz_zerotier_node,
    context: Box<ContextData>,
    task: Option<JoinHandle<()>>,
    settings: Value,
    root: String,
}

unsafe extern "C" fn protect(context: *mut c_void, fd: i32) -> i32 {
    i32::from(
        unsafe { &*context.cast::<ContextData>() }
            .host
            .protect_socket(fd, false),
    )
}

unsafe extern "C" fn direct_packet(context: *mut c_void, epoch: u64, data: meowz_bytes) {
    let host = unsafe { &*context.cast::<ContextData>() };
    if data.data.is_null() || !(20..=65_535).contains(&data.len) {
        return;
    }
    let barrier = *host.reset.borrow();
    let payload = unsafe { std::slice::from_raw_parts(data.data, data.len) }.to_vec();
    let _ = host.direct.try_send(direct::Packet {
        epoch,
        barrier,
        payload,
    });
}

// The direct worker borrows the node until Node::destroy has joined the worker.
struct Replies(*const meowz_zerotier_node);
unsafe impl Send for Replies {}

impl Replies {
    fn send(&self, epoch: u64, payload: &[u8]) {
        unsafe { full().direct_reply.unwrap()(self.0, epoch, input(payload)) };
    }
}

impl Node {
    fn create(run: &Run, root: &str, settings: Value) -> Result<Self> {
        let plan = crate::tun_address_plan::Plan::read(
            &settings,
            run.ipv6,
            crate::tun_address_plan::supported(),
        )?;
        let (tx, ingress) = mpsc::channel(64);
        let (reset, changes) = watch::channel(0);
        let mut callbacks = Box::new(ContextData {
            host: run.host.clone(),
            direct: tx,
            reset,
            dns_generation: Arc::new(AtomicU64::new(run.dns_generation)),
        });
        let json = settings.to_string();
        let options = meowz_zerotier_config_v1 {
            struct_size: size_of::<meowz_zerotier_config_v1>() as u32,
            json: input(&json),
            data_dir: input(root),
            context: (&mut *callbacks as *mut ContextData).cast(),
            protect: Some(protect),
            owner_packages: Some(host::owner_packages),
        };
        let mut handle = ptr::null_mut();
        status(
            unsafe { full().create.unwrap()(&options, &mut handle) },
            "Join ZeroTier",
        )?;
        let mut node = Self {
            handle,
            context: callbacks,
            task: None,
            settings,
            root: root.to_owned(),
        };
        let configured = (|| {
            status(
                unsafe { full().set_direct_handler.unwrap()(handle, Some(direct_packet)) },
                "Configure protected direct egress",
            )?;
            node.update(policy(&node.settings))?;
            let reply = Replies(handle);
            node.task = Some(crate::runtime().spawn(direct::run(
                node.context.host.clone(),
                ingress,
                changes,
                node.context.dns_generation.clone(),
                plan.dns,
                reply,
            )));
            Ok(())
        })();
        if let Err(error) = configured {
            if !node.destroy() {
                // A failed new node was never attached. Retain its context if
                // upstream rejected destruction so workers cannot use freed JNI data.
                std::mem::forget(node);
            }
            return Err(error);
        }
        Ok(node)
    }

    pub fn invalidate_direct(&self) {
        self.context
            .reset
            .send_modify(|epoch| *epoch = epoch.wrapping_add(1));
    }

    pub fn advance_dns(&self, generation: u64) {
        self.context
            .dns_generation
            .store(generation, Ordering::Release);
    }

    pub unsafe fn attach(
        &self,
        engine: *const meowz_engine,
        fd: i32,
        config: &meowz_attachment_config,
        out: *mut *mut meowz_attachment,
    ) -> meowz_status {
        unsafe { full().attach_fd.unwrap()(self.handle, engine, fd, config, out) }
    }

    pub fn destroy(&mut self) -> bool {
        self.invalidate_direct();
        if let Some(task) = self.task.take() {
            task.abort();
            let _ = crate::runtime().block_on(task);
        }
        unsafe { full().destroy.unwrap()(self.handle) == OK }
    }

    pub fn network_changed(&mut self, generation: u64, cidrs: &str) {
        let code = unsafe {
            full().network_changed_with_routes.unwrap()(self.handle, generation, input(cidrs))
        };
        if code == OK {
            self.invalidate_direct();
            if let Ok(cidrs) = serde_json::from_str::<Value>(cidrs) {
                self.settings["local_cidrs"] = cidrs;
            }
        } else {
            log::warn!("MeowZ ZeroTier underlay update failed ({code})");
        }
    }

    fn update(&self, patch: Value) -> Result<()> {
        let mut state = meowz_zerotier_status_v1::default();
        status(
            unsafe { full().get_status.unwrap()(self.handle, &mut state) },
            "Read ZeroTier revision",
        )?;
        let patch = patch.to_string();
        let mut revision = 0;
        status(
            unsafe {
                full().update.unwrap()(self.handle, state.revision, input(&patch), &mut revision)
            },
            "Apply ZeroTier forwarding policy",
        )?;
        self.invalidate_direct();
        Ok(())
    }

    fn can_keep_identity(&self, root: &str, settings: &Value) -> bool {
        self.root == root
            && [
                "network",
                "moons",
                "dns_mode",
                "dns_servers",
                "allow_default",
                "dns_hijacking",
                "tun_address_plan",
            ]
            .iter()
            .all(|key| self.settings[key] == settings[key])
    }
}

fn release_settings(mut settings: Value) -> Result<Value> {
    let object = settings
        .as_object_mut()
        .context("Invalid ZeroTier session settings")?;
    if let Some(value) = object.remove("proxy_forwarding") {
        object.insert("meow_forwarding".into(), value);
    }
    Ok(settings)
}

fn policy(settings: &Value) -> Value {
    let get = |key: &str, default: Value| settings.get(key).cloned().unwrap_or(default);
    let routes = get("routes", json!([]));
    let mut patch = json!({
        "forwarding": true,
        "app_mode": get("app_mode", json!("allow")),
        "packages": get("packages", json!([])),
        "meow_forwarding": get("meow_forwarding", json!(true)),
        "clash_app_mode": get("clash_app_mode", json!("all")),
        "clash_packages": get("clash_packages", json!([])),
        "allow_direct": true,
        "allow_system_dns": true,
    });
    if routes.as_array().is_some_and(Vec::is_empty) {
        patch["route_mode"] = json!("managed");
    } else {
        patch["route_mode"] = json!("explicit");
        patch["routes"] = routes;
    }
    patch
}

pub fn prepare(run: &mut Run, root: &str, settings: Value) -> Result<()> {
    let settings = release_settings(settings)?;
    let enabled = settings["enabled"].as_bool() == Some(true);
    if let Some(current) = &mut run.overlay {
        if enabled
            && current.can_keep_identity(root, &settings)
            && current.settings["local_cidrs"] == settings["local_cidrs"]
        {
            if current.settings != settings {
                current.update(policy(&settings))?;
            }
            current.settings = settings;
            return Ok(());
        }
        ensure!(
            current.destroy(),
            "Previous ZeroTier node is still stopping"
        );
        run.overlay = None;
    }
    if enabled {
        run.overlay = Some(Node::create(run, root, settings)?);
    }
    Ok(())
}

#[export_name = "Java_io_github_bryanheby_meowz_android_core_ZeroTierNative_nativeApplyZeroTier"]
pub extern "system" fn apply(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    settings: JString,
) -> jint {
    let result = (|| -> Result<jint> {
        let root = read(&mut env, &root)?;
        let mut settings = release_settings(serde_json::from_str(&read(&mut env, &settings)?)?)?;
        let mut slot = RUN.lock();
        let run = slot
            .as_mut()
            .filter(|run| run.ready())
            .context("VPN engine is stopped")?;
        if let Some(active_plan) = run
            .overlay
            .as_ref()
            .and_then(|node| node.settings.get("tun_address_plan"))
        {
            // The VpnService can change addresses only by reattaching the device.
            // Live provider policy calls normally omit this attachment field.
            if let Some(proposed) = settings.get("tun_address_plan") {
                ensure!(
                    proposed == active_plan,
                    "TUN plan changed; rebuild attachment"
                );
            }
            settings["tun_address_plan"] = active_plan.clone();
        }
        match (
            run.overlay.as_mut(),
            settings["enabled"].as_bool() == Some(true),
        ) {
            (None, false) => Ok(0),
            (Some(node), true)
                if node.can_keep_identity(&root, &settings)
                    && node.settings["local_cidrs"] == settings["local_cidrs"] =>
            {
                if node.settings != settings {
                    node.update(policy(&settings))?;
                }
                node.settings = settings;
                Ok(0)
            }
            _ => Ok(1),
        }
    })();
    result.unwrap_or_else(|error| crate::error_status(Err(error)))
}

#[export_name = "Java_io_github_bryanheby_meowz_android_core_ZeroTierNative_nativeSetProxyForwarding"]
pub extern "system" fn set_proxy(_env: JNIEnv, _class: JClass, enabled: jboolean) -> jint {
    crate::error_status((|| {
        let mut slot = RUN.lock();
        let node = slot
            .as_mut()
            .filter(|run| run.ready())
            .and_then(|run| run.overlay.as_mut())
            .context("ZeroTier is disabled")?;
        let enabled = enabled != JNI_FALSE;
        node.update(json!({ "meow_forwarding": enabled }))?;
        node.settings["meow_forwarding"] = json!(enabled);
        Ok(())
    })())
}

#[export_name = "Java_io_github_bryanheby_meowz_android_core_ZeroTierNative_nativeInspectMoon"]
pub extern "system" fn moon(env: JNIEnv, _class: JClass, bytes: JByteArray) -> jstring {
    if !env
        .get_array_length(&bytes)
        .is_ok_and(|len| (1..=16_384).contains(&len))
    {
        return ptr::null_mut();
    }
    let Ok(bytes) = env.convert_byte_array(bytes) else {
        return ptr::null_mut();
    };
    let mut world = 0;
    if unsafe { full().validate_moon.unwrap()(input(&bytes), &mut world) } == OK {
        string(&env, format!("{world:016x}"))
    } else {
        ptr::null_mut()
    }
}
