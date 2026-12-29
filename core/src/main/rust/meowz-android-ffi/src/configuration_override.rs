//! Startup overrides change only the runtime copy. The engine still owns DNS
//! injection and the legacy behavior of an unset IPv6 key.

use anyhow::{Context, Result};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE};
use jni::JNIEnv;
#[derive(Debug, serde::Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
enum ProcessLookupMode {
    Always,
    Strict,
    Off,
}

impl ProcessLookupMode {
    fn as_str(&self) -> &'static str {
        match self {
            Self::Always => "always",
            Self::Strict => "strict",
            Self::Off => "off",
        }
    }
}

fn runtime_yaml(yaml: &str, enabled: bool) -> Result<String> {
    crate::profile::parse_on_stack(yaml, move |yaml| {
        let mut doc: serde_yaml::Value =
            serde_yaml::from_str(yaml).context("parsing profile YAML")?;
        let map = doc.as_mapping_mut().context("expected a profile mapping")?;
        // An explicit top-level key also wins over any YAML merge.
        map.insert("ipv6".into(), enabled.into());
        serde_yaml::to_string(&doc).context("serializing runtime profile")
    })
    .context("starting the YAML parser")?
}

#[derive(Debug, serde::Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
enum FakeIpFilterMode {
    Blacklist,
    Whitelist,
}

#[derive(Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct FakeIpFilterOverride {
    patterns: Option<Vec<String>>,
    mode: Option<FakeIpFilterMode>,
}

pub(crate) fn source_dns_requires_builtin(yaml: &str) -> Result<bool> {
    crate::profile::parse_on_stack(yaml, |yaml| {
        let mut doc: serde_yaml::Value =
            serde_yaml::from_str(yaml).context("parsing profile YAML")?;
        doc.apply_merge().context("applying profile YAML merges")?;
        let map = doc.as_mapping().context("expected a profile mapping")?;
        Ok(map
            .get("dns")
            .is_some_and(|dns| !dns.is_null() && !dns.is_mapping()))
    })
    .context("starting the YAML parser")?
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeSourceDnsRequiresBuiltin(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
) -> jboolean {
    let result = (|| -> Result<bool> {
        let yaml: String = env.get_string(&yaml)?.into();
        source_dns_requires_builtin(&yaml)
    })();
    match result {
        Ok(required) => jboolean::from(required),
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "Could not inspect the profile DNS shape",
            );
            JNI_FALSE
        }
    }
}

fn overlay_dns_mapping(
    map: &mut serde_yaml::Mapping,
    builtin_dns: bool,
) -> Result<&mut serde_yaml::Mapping> {
    use serde_yaml::Value;
    let block = map.entry("dns".into()).or_insert(Value::Null);
    // Built-in has always discarded a non-mapping authored DNS block.
    // Other modes still require their actual profile DNS to be a map.
    if block.is_null() || (builtin_dns && !block.is_mapping()) {
        *block = Value::Mapping(serde_yaml::Mapping::new());
    }
    block.as_mapping_mut().context("expected a DNS mapping")
}

pub(crate) fn fake_ip_filter_yaml(
    yaml: &str,
    options: FakeIpFilterOverride,
    builtin_dns: bool,
) -> Result<String> {
    crate::profile::parse_on_stack(yaml, move |yaml| {
        use serde_yaml::Value;
        let mut doc: Value = serde_yaml::from_str(yaml).context("parsing profile YAML")?;
        doc.apply_merge().context("applying profile YAML merges")?;
        let map = doc.as_mapping_mut().context("expected a profile mapping")?;
        if options.patterns.is_none() && options.mode.is_none() {
            return serde_yaml::to_string(&doc).context("serializing runtime profile");
        }
        let dns = overlay_dns_mapping(map, builtin_dns)?;
        anyhow::ensure!(
            crate::dns_override::fake_ip_filter_mode_supported(dns.get("fake-ip-filter-mode"))
                || (options.mode.is_some() && options.patterns.is_some()),
            "replace both Fake-IP mode and patterns when the profile uses an unsupported mode"
        );
        if let Some(patterns) = options.patterns {
            anyhow::ensure!(patterns.len() <= 256, "too many filter patterns");
            let mut seen = std::collections::HashSet::new();
            for pattern in &patterns {
                let domain = pattern.strip_prefix("+.").unwrap_or(pattern);
                anyhow::ensure!(
                    seen.insert(pattern)
                        && !domain.is_empty()
                        && domain.len() <= 253
                        && domain.split('.').all(|label| {
                            !label.is_empty()
                                && label.len() <= 63
                                && !label.starts_with('-')
                                && !label.ends_with('-')
                                && label.bytes().all(|c| {
                                    c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-'
                                })
                        }),
                    "invalid Fake-IP filter pattern"
                );
            }
            dns.insert("fake-ip-filter".into(), serde_yaml::to_value(&patterns)?);
        }
        if let Some(mode) = options.mode {
            let wire = match mode {
                FakeIpFilterMode::Blacklist => "blacklist",
                FakeIpFilterMode::Whitelist => "whitelist",
            };
            dns.insert("fake-ip-filter-mode".into(), wire.into());
        }
        serde_yaml::to_string(&doc).context("serializing runtime profile")
    })
    .context("starting the YAML parser")?
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeOverrideFakeIpFilter(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
    options: JString,
    builtin_dns: jboolean,
) -> jstring {
    let result = (|| -> Result<String> {
        let yaml: String = env.get_string(&yaml)?.into();
        let options: String = env.get_string(&options)?.into();
        fake_ip_filter_yaml(
            &yaml,
            serde_json::from_str(&options)?,
            builtin_dns != JNI_FALSE,
        )
    })();
    match result {
        Ok(runtime) => env
            .new_string(runtime)
            .map_or(std::ptr::null_mut(), |s| s.into_raw()),
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "Could not prepare the saved Fake-IP filter. If the profile uses an unsupported mode, replace both the mode and patterns.",
            );
            std::ptr::null_mut()
        }
    }
}

#[derive(Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct DnsHostsOverride {
    hosts: Option<std::collections::BTreeMap<String, std::net::IpAddr>>,
    use_hosts: Option<bool>,
}

pub(crate) fn dns_hosts_yaml(
    yaml: &str,
    options: DnsHostsOverride,
    builtin_dns: bool,
) -> Result<String> {
    crate::profile::parse_on_stack(yaml, move |yaml| {
        use serde_yaml::Value;
        let mut doc: Value = serde_yaml::from_str(yaml).context("parsing profile YAML")?;
        doc.apply_merge().context("applying profile YAML merges")?;
        let map = doc.as_mapping_mut().context("expected a profile mapping")?;
        if let Some(hosts) = options.hosts {
            anyhow::ensure!(hosts.len() <= 256, "too many host records");
            for name in hosts.keys() {
                anyhow::ensure!(
                    !name.is_empty()
                        && name.len() <= 253
                        && name.split('.').all(|label| {
                            !label.is_empty()
                                && label.len() <= 63
                                && !label.starts_with('-')
                                && !label.ends_with('-')
                                && label.bytes().all(|c| {
                                    c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-'
                                })
                        }),
                    "invalid host record name"
                );
            }
            map.insert("hosts".into(), serde_yaml::to_value(hosts)?);
        }
        if let Some(enabled) = options.use_hosts {
            overlay_dns_mapping(map, builtin_dns)?.insert("use-hosts".into(), enabled.into());
        }
        serde_yaml::to_string(&doc).context("serializing runtime profile")
    })
    .context("starting the YAML parser")?
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeOverrideDnsHosts(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
    options: JString,
    builtin_dns: jboolean,
) -> jstring {
    let result = (|| -> Result<String> {
        let yaml: String = env.get_string(&yaml)?.into();
        let options: String = env.get_string(&options)?.into();
        dns_hosts_yaml(
            &yaml,
            serde_json::from_str(&options)?,
            builtin_dns != JNI_FALSE,
        )
    })();
    match result {
        Ok(runtime) => env
            .new_string(runtime)
            .map_or(std::ptr::null_mut(), |s| s.into_raw()),
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "Could not prepare the profile with the saved DNS hosts overrides",
            );
            std::ptr::null_mut()
        }
    }
}

#[derive(Debug, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct CoreBehaviorOverride {
    unified_delay: Option<bool>,
    tcp_concurrent: Option<bool>,
    find_process_mode: Option<ProcessLookupMode>,
    log_level: Option<crate::log_level::LogLevelOverride>,
}

fn core_behavior_yaml(yaml: &str, options: CoreBehaviorOverride) -> Result<String> {
    anyhow::ensure!(options.find_process_mode != Some(ProcessLookupMode::Strict));
    crate::profile::parse_on_stack(yaml, move |yaml| {
        let mut doc: serde_yaml::Value =
            serde_yaml::from_str(yaml).context("parsing profile YAML")?;
        let map = doc.as_mapping_mut().context("expected a profile mapping")?;
        if let Some(value) = options.unified_delay {
            map.insert("unified-delay".into(), value.into());
        }
        if let Some(value) = options.tcp_concurrent {
            map.insert("tcp-concurrent".into(), value.into());
        }
        if let Some(value) = options.find_process_mode {
            map.insert("find-process-mode".into(), value.as_str().into());
        }
        if let Some(value) = options.log_level {
            map.insert("log-level".into(), value.as_str().into());
        }
        serde_yaml::to_string(&doc).context("serializing runtime profile")
    })
    .context("starting the YAML parser")?
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeOverrideCoreBehavior(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
    options: JString,
) -> jstring {
    let result = (|| -> Result<String> {
        let yaml: String = env.get_string(&yaml)?.into();
        let options: String = env.get_string(&options)?.into();
        core_behavior_yaml(&yaml, serde_json::from_str(&options)?)
    })();
    match result {
        Ok(runtime) => env
            .new_string(runtime)
            .map_or(std::ptr::null_mut(), |s| s.into_raw()),
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "Could not prepare the profile with the saved core behavior overrides",
            );
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativePreviewProfileOverrides(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
) -> jstring {
    let Ok(yaml) = env.get_string(&yaml) else {
        return std::ptr::null_mut();
    };
    let yaml = String::from(yaml);
    let Ok(raw) = profile_raw(&yaml) else {
        return std::ptr::null_mut();
    };
    let Ok(Ok(mixed_port)) = crate::profile::parse_on_stack(&yaml, |yaml| {
        crate::profile::mixed_profile_port(&crate::profile::mapping(yaml)?)
    }) else {
        return std::ptr::null_mut();
    };
    let preview = serde_json::json!({
        "ipv6": raw.ipv6,
        "mixedPort": mixed_port,
        "unifiedDelay": raw.unified_delay.unwrap_or(false),
        "tcpConcurrent": raw.tcp_concurrent.unwrap_or(true),
        "logLevel": log_level(raw.log_level.as_deref()),
        "findProcessMode": if raw.find_process_mode.as_deref().is_some_and(|mode| mode.eq_ignore_ascii_case("off")) { "off" } else { "always" },
    });
    env.new_string(preview.to_string())
        .map_or(std::ptr::null_mut(), |s| s.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeOverrideIpv6(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
    enabled: jboolean,
) -> jstring {
    let Ok(yaml) = env.get_string(&yaml) else {
        return std::ptr::null_mut();
    };
    let yaml: String = yaml.into();
    match runtime_yaml(&yaml, enabled != JNI_FALSE) {
        Ok(runtime) => env
            .new_string(runtime)
            .map_or(std::ptr::null_mut(), |s| s.into_raw()),
        Err(err) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", format!("{err:#}"));
            std::ptr::null_mut()
        }
    }
}

/// Read the profile choice using the same strip and parse as engine startup.
/// This performs no DNS setup or provider fetches.
#[derive(serde::Deserialize)]
#[serde(rename_all = "kebab-case")]
struct ProfilePreview {
    ipv6: Option<bool>,
    unified_delay: Option<bool>,
    tcp_concurrent: Option<bool>,
    log_level: Option<String>,
    find_process_mode: Option<String>,
}

fn profile_raw(yaml: &str) -> Result<ProfilePreview> {
    crate::profile::parse_on_stack(yaml, |yaml| {
        let map = crate::profile::stripped(yaml)?;
        Ok(serde_yaml::from_value(serde_yaml::Value::Mapping(map))?)
    })?
}

pub(crate) fn log_level(value: Option<&str>) -> &'static str {
    match value.map(str::to_ascii_lowercase).as_deref() {
        Some("debug") => "debug",
        Some("warning" | "warn") => "warning",
        Some("error") => "error",
        Some("silent") => "silent",
        _ => "info",
    }
}

fn profile_ipv6(yaml: &str) -> Result<Option<bool>> {
    Ok(profile_raw(yaml)?.ipv6)
}

#[no_mangle]
pub extern "system" fn Java_io_github_bryanheby_meowz_android_core_MeowzAndroidCore_nativeProfileIpv6(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
) -> jint {
    let Ok(yaml) = env.get_string(&yaml) else {
        return -2;
    };
    let yaml: String = yaml.into();
    match profile_ipv6(&yaml) {
        Ok(Some(false)) => 0,
        Ok(Some(true)) => 1,
        Ok(None) => -1,
        Err(_) => -2,
    }
}
