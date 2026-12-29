use crate::{
    dns_override::{engine_dns_block, DnsIssue, DnsUpstreams},
    ffi,
    nameserver_policy_override::NameserverPolicyOverride,
};
use anyhow::{bail, Context, Result};
use serde_yaml::{Mapping, Value};
use std::io;

#[path = "../../../../../../core-contract/src/main/rust/mixed_policy.rs"]
mod mixed_policy;

pub fn parse_on_stack<F, T>(yaml: &str, parse: F) -> io::Result<T>
where
    F: FnOnce(&str) -> T + Send,
    T: Send,
{
    std::thread::scope(|scope| {
        std::thread::Builder::new()
            .name("android-yaml".into())
            .stack_size(8 * 1024 * 1024)
            .spawn_scoped(scope, move || parse(yaml))
            .map(|handle| match handle.join() {
                Ok(value) => value,
                Err(payload) => std::panic::resume_unwind(payload),
            })
    })
}

pub fn mapping(yaml: &str) -> Result<Mapping> {
    let mut doc: Value = serde_yaml::from_str(yaml).context("Invalid profile YAML")?;
    doc.apply_merge().context("Invalid profile YAML merge")?;
    match doc {
        Value::Mapping(map) => Ok(map),
        _ => bail!("The profile must be a YAML mapping"),
    }
}

#[cfg(target_os = "android")]
pub(crate) fn profile_mixed_capability() -> u32 {
    use std::sync::OnceLock;
    static CAPABILITY: OnceLock<u32> = OnceLock::new();
    *CAPABILITY.get_or_init(|| {
        // SAFETY: only query the exact, already-loaded MeowZ library; the
        // handle remains live throughout the optional version call.
        unsafe {
            let library = libc::dlopen(
                c"libmeowz_ffi.so".as_ptr(),
                libc::RTLD_NOW | libc::RTLD_NOLOAD,
            );
            if library.is_null() {
                return 0;
            }
            let symbol = libc::dlsym(library, c"meowz_android_profile_mixed_version".as_ptr());
            let supported = !symbol.is_null() && {
                let version: unsafe extern "C" fn() -> u32 = std::mem::transmute(symbol);
                version() == 1
            };
            let isolated =
                !libc::dlsym(library, c"meowz_attachment_mixed_status".as_ptr()).is_null();
            libc::dlclose(library);
            if supported && isolated {
                2
            } else {
                u32::from(supported)
            }
        }
    })
}

#[cfg(not(target_os = "android"))]
pub(crate) fn profile_mixed_capability() -> u32 {
    0
}

pub fn stripped(yaml: &str) -> Result<Mapping> {
    stripped_for(yaml, profile_mixed_capability())
}

pub(crate) fn mixed_profile_port(map: &Mapping) -> Result<Option<u16>> {
    map.get("mixed-port")
        .map(|value| {
            value
                .as_u64()
                .and_then(|port| u16::try_from(port).ok())
                .context("mixed-port must be an integer between 0 and 65535")
        })
        .transpose()
}

pub(crate) fn apply_mixed_override(yaml: &str, override_port: u16) -> Result<String> {
    let mut map = mapping(yaml)?;
    apply_mixed_policy(&mut map, Some(override_port))?;
    Ok(serde_yaml::to_string(&map)?)
}

fn apply_mixed_policy(map: &mut Mapping, override_port: Option<u16>) -> Result<()> {
    let policy = mixed_policy::resolve_mixed(mixed_profile_port(map)?, override_port);
    map.insert("mixed-port".into(), policy.port.into());
    if policy.loopback_only && policy.port != 0 {
        map.insert("allow-lan".into(), false.into());
        map.insert("bind-address".into(), "127.0.0.1".into());
    }
    Ok(())
}

fn stripped_for(yaml: &str, profile_mixed: u32) -> Result<Mapping> {
    let mut map = mapping(yaml)?;
    if profile_mixed == 0 {
        map.remove("mixed-port");
    } else if profile_mixed >= 2 {
        apply_mixed_policy(&mut map, None)?;
    }
    for key in [
        "port",
        "socks-port",
        "tproxy-port",
        "listeners",
        "sniffer",
        "subscriptions",
        "external-controller",
        "external-controller-tls",
    ] {
        map.remove(key);
    }
    if !map.contains_key("connection-notes") {
        map.insert("connection-notes".into(), true.into());
    }
    Ok(map)
}

pub fn dns_flags(mode: &DnsUpstreams, policy: &NameserverPolicyOverride) -> u32 {
    proxy_flags(mode)
        | if policy.uses_prepared_geoip() {
            ffi::MEOWZ_DNS_REQUIRE_FALLBACK_GEOIP
        } else {
            0
        }
}

pub fn proxy_flags(mode: &DnsUpstreams) -> u32 {
    if mode.requires_profile() {
        ffi::MEOWZ_DNS_REQUIRE_PRIMARY_PROXY_CAPABILITIES
    } else {
        0
    }
}

pub fn dns_error(code: ffi::meowz_status) -> DnsIssue {
    match code as u32 {
        ffi::MEOWZ_DNS_GEOIP_UNAVAILABLE => DnsIssue::GeoIpUnavailable,
        ffi::MEOWZ_DNS_PROXY_UNAVAILABLE | ffi::MEOWZ_DNS_PROXY_UDP_UNSUPPORTED => {
            DnsIssue::ProxyUnavailable
        }
        ffi::MEOWZ_EXPIRED => DnsIssue::ProfileChanged,
        _ => DnsIssue::ResolverRejected,
    }
}

pub fn validate(
    yaml: &str,
    home: &str,
    flags: u32,
    snapshot: Option<&crate::fallback_geoip::Snapshot>,
) -> Result<()> {
    let mut error = ffi::Diagnostic::default();
    let code = error.call(|buffer, capacity, required| unsafe {
        ffi::meowz_config_validate_ex(
            ffi::input(yaml),
            ffi::input(home),
            flags,
            snapshot.map_or(std::ptr::null(), |reader| reader.as_ptr()),
            buffer,
            capacity,
            required,
        )
    });
    if code == ffi::OK {
        return Ok(());
    }
    match code as u32 {
        ffi::MEOWZ_DNS_GEOIP_UNAVAILABLE
        | ffi::MEOWZ_DNS_PROXY_UNAVAILABLE
        | ffi::MEOWZ_DNS_PROXY_UDP_UNSUPPORTED => Err(dns_error(code).into()),
        _ => {
            let detail = error.message();
            anyhow::ensure!(
                !detail.is_empty(),
                "Could not validate the profile (MeowZ status {code})"
            );
            bail!("{detail}");
        }
    }
}

pub fn prepare(
    yaml: &str,
    mode: &DnsUpstreams,
    policy: &NameserverPolicyOverride,
) -> Result<(Mapping, Option<Value>)> {
    let mut map = stripped(yaml)?;
    let profile_dns = map.remove("dns");
    let dns = engine_dns_block(profile_dns.clone(), mode, policy)?;
    map.insert("dns".into(), Value::Mapping(dns));
    Ok((map, profile_dns))
}

#[cfg(test)]
mod listener_tests {
    use super::*;

    #[test]
    fn mixed_is_retained_only_for_a_compatible_embedded_runtime() {
        let yaml = "mixed-port: 7890\nallow-lan: true\nbind-address: 127.0.0.2\nauthentication: ['fixture:example']\nsocks-port: 7891\nlisteners: []\nexternal-controller: localhost:9090\n";
        let current = stripped_for(yaml, 2).unwrap();
        assert_eq!(
            current.get("mixed-port").and_then(Value::as_u64),
            Some(7890)
        );
        assert_eq!(
            current.get("allow-lan").and_then(Value::as_bool),
            Some(true)
        );
        assert_eq!(
            current.get("bind-address").and_then(Value::as_str),
            Some("127.0.0.2")
        );
        assert!(current.contains_key("authentication"));
        for key in ["socks-port", "listeners", "external-controller"] {
            assert!(!current.contains_key(key));
        }
        let legacy = stripped_for(yaml, 0).unwrap();
        assert!(!legacy.contains_key("mixed-port"));
    }

    #[test]
    fn safe_default_and_explicit_zero() {
        let yaml = "allow-lan: true\nbind-address: '*'\n";
        let default = stripped_for(yaml, 2).unwrap();
        assert_eq!(
            default.get("mixed-port").and_then(Value::as_u64),
            Some(7895)
        );
        assert_eq!(
            default.get("allow-lan").and_then(Value::as_bool),
            Some(false)
        );
        assert_eq!(
            default.get("bind-address").and_then(Value::as_str),
            Some("127.0.0.1")
        );
        assert!(!stripped_for(yaml, 1).unwrap().contains_key("mixed-port"));
        assert!(stripped_for("mixed-port: 65536\n", 2).is_err());
        assert_eq!(
            stripped_for("mixed-port: 0\n", 2)
                .unwrap()
                .get("mixed-port")
                .and_then(Value::as_u64),
            Some(0)
        );
    }
}
