use crate::{
    dns_override::{engine_dns_block, has_list, safe_endpoint, DnsIssue, DnsUpstreams},
    fallback_geoip::{self, ActivationKey, Snapshot},
    ffi::*,
    nameserver_policy_override::NameserverPolicyOverride,
    profile, read, string, RUN,
};
use anyhow::{bail, Result};
use jni::{
    objects::{JClass, JString},
    sys::{jboolean, jlong, jstring, JNI_FALSE},
    JNIEnv,
};
use serde_yaml::{Mapping, Value};
use std::{ffi::c_void, ptr};

pub(crate) struct Dns {
    pub profile_id: i64,
    pub profile_dns: Option<Value>,
    pub source_dns_requires_builtin: bool,
    pub policy: NameserverPolicyOverride,
    pub geoip: Option<Snapshot>,
    pub mode: DnsUpstreams,
    pub applied_block: Mapping,
    pub captive_portal: crate::captive_portal::CaptivePortal,
    applied_revision: u64,
}

impl Dns {
    pub fn decode(settings: &str, policy: &str, profile: i64) -> Result<Self> {
        let (mode, owner) =
            DnsUpstreams::decode_scoped(settings).map_err(|_| DnsIssue::InvalidSettings)?;
        mode.require_scope(owner, profile)?;
        Self::from_mode(mode, policy)
    }

    pub fn decode_unscoped(settings: &str, policy: &str) -> Result<Self> {
        let (mode, _) =
            DnsUpstreams::decode_scoped(settings).map_err(|_| DnsIssue::InvalidSettings)?;
        Self::from_mode(mode, policy)
    }

    fn from_mode(mode: DnsUpstreams, policy: &str) -> Result<Self> {
        mode.check_android_support()?;
        let policy =
            NameserverPolicyOverride::decode(policy).map_err(|_| DnsIssue::InvalidSettings)?;
        Ok(Self {
            profile_id: 0,
            profile_dns: None,
            source_dns_requires_builtin: false,
            policy,
            geoip: None,
            mode,
            applied_block: Mapping::new(),
            captive_portal: Default::default(),
            applied_revision: 1,
        })
    }

    fn activation_key(&self) -> ActivationKey {
        ActivationKey {
            profile: self.profile_id,
            mode: self.mode.clone(),
            policy: self.policy.clone(),
        }
    }

    pub fn reader_for_start(&self, token: i64, recovery: bool) -> Result<Option<Snapshot>> {
        if self.policy.uses_prepared_geoip() {
            let snapshot = if token > 0 {
                fallback_geoip::transition_reader(token, &self.activation_key(), recovery, true)?
            } else {
                fallback_geoip::prepare()?
            };
            Ok(Some(snapshot))
        } else {
            Ok(None)
        }
    }

    fn candidate(&self, mode: &DnsUpstreams) -> Result<Mapping> {
        if self.source_dns_requires_builtin && mode != &DnsUpstreams::Builtin {
            bail!(DnsIssue::ResolverRejected);
        }
        let mut candidate = engine_dns_block(self.profile_dns.clone(), mode, &self.policy)?;
        self.captive_portal.apply_dns(&mut candidate);
        for key in ["store-fake-ip", "fake-ip-range6"] {
            if let Some(value) = self.applied_block.get(key) {
                if key == "store-fake-ip" || !candidate.contains_key(key) {
                    candidate.insert(key.into(), value.clone());
                }
            }
        }
        Ok(candidate)
    }
}

struct Persist {
    staged: String,
    target: String,
    failed: bool,
}

impl Persist {
    fn rename(&mut self) -> Result<()> {
        std::fs::rename(&self.staged, &self.target).map_err(|_| {
            self.failed = true;
            DnsIssue::SaveFailed.into()
        })
    }
}

unsafe extern "C" fn save_preference(context: *mut c_void) -> i32 {
    i32::from(unsafe { &mut *context.cast::<Persist>() }.rename().is_ok())
}

struct Candidate(*mut meowz_dns_candidate);
impl Drop for Candidate {
    fn drop(&mut self) {
        unsafe { meowz_dns_candidate_release(self.0) };
    }
}

fn commit(mode: DnsUpstreams, profile: i64, apply_live: bool, mut persist: Persist) -> Result<()> {
    if !apply_live {
        return persist.rename();
    }
    let mut slot = RUN.lock();
    let run = slot
        .as_mut()
        .filter(|run| run.ready() && run.dns.profile_id == profile)
        .ok_or(DnsIssue::ProfileChanged)?;
    let engine = run.engine;
    let mut revision = 0;
    let code = unsafe { meowz_engine_get_dns_revision(engine, &mut revision) };
    if code != OK {
        bail!(profile::dns_error(code));
    }
    let candidate = run.dns.candidate(&mode)?;
    let yaml = serde_yaml::to_string(&candidate)?;
    let mut handle = ptr::null_mut();
    let mut error = Diagnostic::default();
    let code = error.call(|buffer, capacity, needed| unsafe {
        meowz_engine_prepare_dns_ex(
            engine,
            revision,
            input(&yaml),
            profile::proxy_flags(&mode),
            &mut handle,
            buffer,
            capacity,
            needed,
        )
    });
    if code != OK {
        bail!(profile::dns_error(code));
    }
    let candidate_handle = Candidate(handle);
    let code = unsafe {
        meowz_engine_commit_dns(
            engine,
            candidate_handle.0,
            Some(save_preference),
            (&mut persist as *mut Persist).cast(),
            &mut revision,
        )
    };
    if persist.failed {
        bail!(DnsIssue::SaveFailed);
    }
    if code != OK {
        bail!(profile::dns_error(code));
    }
    run.dns.applied_block = candidate;
    run.dns.applied_revision = revision;
    run.dns.mode = mode;
    Ok(())
}

fn result_to_java(env: &JNIEnv, result: Result<()>) -> jstring {
    result.err().map_or(ptr::null_mut(), |error| {
        string(
            env,
            error
                .downcast::<DnsIssue>()
                .unwrap_or(DnsIssue::ResolverRejected)
                .to_string(),
        )
    })
}

core_jni! { fn nativeCommitDns(mut env: JNIEnv, _class: JClass, settings: JString, staged: JString,
    target: JString, profile: jlong, live: jboolean) -> jstring {
    let result = (|| {
        let settings = read(&mut env, &settings).map_err(|_| DnsIssue::InvalidSettings)?;
        let (mode, owner) = DnsUpstreams::decode_scoped(&settings).map_err(|_| DnsIssue::InvalidSettings)?;
        mode.check_android_support()?;
        mode.require_scope(owner, profile)?;
        let persist = Persist { staged: read(&mut env, &staged)?, target: read(&mut env, &target)?, failed: false };
        commit(mode, profile, live != JNI_FALSE, persist)
    })();
    result_to_java(&env, result)
} }

core_jni! { fn nativeCheckCachedDnsForProfile(mut env: JNIEnv, _class: JClass, yaml: JString, settings: JString,
    policy: JString, profile: jlong, transition: jlong, recovery: jboolean) -> jstring {
    let result = (|| {
        let yaml = read(&mut env, &yaml)?;
        let mut dns = Dns::decode_unscoped(&read(&mut env, &settings)?, &read(&mut env, &policy)?)?;
        dns.profile_id = profile;
        if dns.policy.uses_prepared_geoip() {
            dns.geoip = Some(if transition > 0 {
                fallback_geoip::transition_reader(transition, &dns.activation_key(), recovery != JNI_FALSE, false)?
            } else if profile > 0 {
                RUN.lock().as_ref().filter(|run| run.dns.profile_id == profile && run.dns.policy == dns.policy)
                    .and_then(|run| run.dns.geoip.clone()).ok_or(DnsIssue::ProfileChanged)?
            } else { fallback_geoip::prepare()? });
        }
        if dns.mode.requires_profile() {
            let prepared = profile::parse_on_stack(&yaml, |yaml| {
                Ok::<_, anyhow::Error>(serde_yaml::to_string(&profile::prepare(yaml, &dns.mode, &dns.policy)?.0)?)
            })??;
            profile::validate(&prepared, &crate::home()?, profile::dns_flags(&dns.mode, &dns.policy), dns.geoip.as_ref())?;
        }
        Ok(())
    })();
    result_to_java(&env, result)
} }

core_jni! { fn nativeBeginFallbackGeoIpTransition(_env: JNIEnv, _class: JClass) -> jlong { fallback_geoip::begin() } }

core_jni! { fn nativeDiscardFallbackGeoIpTransition(_env: JNIEnv, _class: JClass, token: jlong) { fallback_geoip::discard(token); } }

core_jni! { fn nativeCheckFallbackGeoIp(_env: JNIEnv, _class: JClass) -> jboolean { jboolean::from(fallback_geoip::prepare().is_ok()) } }

core_jni! { fn nativeStageFallbackGeoIpTransition(mut env: JNIEnv, _class: JClass, token: jlong,
    previous_profile: jlong, previous_needs_reader: jboolean, profile: jlong, settings: JString, policy: JString) -> jlong {
    let stage = (|| -> Result<jlong> {
        let mut dns = Dns::decode_unscoped(&read(&mut env, &settings)?, &read(&mut env, &policy)?)?;
        dns.profile_id = profile;
        let previous = {
            let slot = RUN.lock();
            let run = slot.as_ref().filter(|run| run.dns.profile_id == previous_profile).ok_or(DnsIssue::ProfileChanged)?;
            run.dns.geoip.clone().map(|reader| (run.dns.activation_key(), reader))
        };
        if previous_needs_reader != JNI_FALSE && previous.is_none() { bail!(DnsIssue::ProfileChanged); }
        let candidate = dns.reader_for_start(0, false)?.map(|reader| (dns.activation_key(), reader));
        let holds = candidate.is_some() || previous.is_some();
        fallback_geoip::stage(token, candidate, previous)?;
        Ok(if holds { token } else { 0 })
    })();
    stage.unwrap_or_else(|error| if error.downcast_ref::<DnsIssue>() == Some(&DnsIssue::GeoIpUnavailable) { -1 } else { -2 })
} }

core_jni! { fn nativeDnsStatus(env: JNIEnv, _class: JClass) -> jstring {
    let slot = RUN.lock();
    let Some(run) = slot.as_ref().filter(|run| run.ready()) else { return ptr::null_mut(); };
    let dns = &run.dns;
    let block = &dns.applied_block;
    let list = |key| block.get(key).and_then(Value::as_sequence).into_iter().flatten().take(12)
        .filter_map(Value::as_str).map(safe_endpoint).collect::<Vec<_>>();
    let missing = matches!(dns.mode, DnsUpstreams::Inherit | DnsUpstreams::Profile)
        && !dns.profile_dns.as_ref().and_then(Value::as_mapping).is_some_and(|map| has_list(map, "nameserver"));
    let mut result = serde_json::json!({
        "mode": dns.mode.mode(), "missingMain": missing, "primary": list("nameserver"),
        "fallback": list("fallback"), "direct": list("direct-nameserver"), "node": list("proxy-server-nameserver"),
        "bootstrap": list("default-nameserver"),
        "policyEntries": block.get("nameserver-policy").and_then(Value::as_mapping).map_or(0, Mapping::len),
        "runningProfileId": (dns.profile_id > 0).then_some(dns.profile_id),
    });
    if let Ok(details) = output(|buf, cap, needed| unsafe { meowz_engine_get_dns_details(run.engine, buf, cap, needed) }) {
        if let Ok(details) = serde_json::from_str::<serde_json::Value>(&details) {
            if details["revision"].as_u64() != Some(dns.applied_revision) {
                result["mode"] = serde_json::json!("external");
                result["missingMain"] = serde_json::json!(false);
            }
            let upstreams = &details["upstreams"];
            for key in ["primary", "fallback", "direct", "node", "bootstrap"] {
                if let Some(entries) = upstreams[key].as_array() {
                    result[key] = serde_json::json!(entries.iter().take(12)
                        .filter_map(|entry| entry["endpoint"].as_str()).collect::<Vec<_>>());
                }
            }
            if let Some(count) = upstreams["policyEntries"].as_u64() {
                result["policyEntries"] = serde_json::json!(count);
            }
        }
    }
    string(&env, result.to_string())
} }
