//! Versioned settings shared with the VpnService and the embedded MeowZ library.
use std::net::{Ipv4Addr, Ipv6Addr};
use std::sync::OnceLock;

use anyhow::{ensure, Result};
use serde::Deserialize;
use serde_json::Value;

const VERSION: u32 = 1;

pub(crate) fn supported() -> bool {
    static SUPPORTED: OnceLock<bool> = OnceLock::new();
    *SUPPORTED.get_or_init(|| {
        // Probe the linked DSO, not an arbitrary same-named global symbol. Do not
        // introduce a link-time dependency on this addition to the 1.x C ABI.
        unsafe {
            let library = libc::dlopen(
                c"libmeowz_ffi.so".as_ptr(),
                libc::RTLD_NOW | libc::RTLD_NOLOAD,
            );
            if library.is_null() {
                return false;
            }
            let symbol = libc::dlsym(library, c"meowz_tun_address_plan_version".as_ptr());
            let result = !symbol.is_null() && {
                let version: unsafe extern "C" fn() -> u32 = std::mem::transmute(symbol);
                version() == VERSION
            };
            libc::dlclose(library);
            result
        }
    })
}

pub(crate) struct Plan {
    pub(crate) ipv4: String,
    pub(crate) ipv6: String,
    pub(crate) dns: Ipv4Addr,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawPlan {
    version: u32,
    ipv4_address: Ipv4Addr,
    ipv4_prefix: u8,
    ipv4_dns: Ipv4Addr,
    ipv6_address: Option<Ipv6Addr>,
    ipv6_prefix: Option<u8>,
}

impl Plan {
    pub(crate) fn read(settings: &Value, ipv6_available: bool, capable: bool) -> Result<Self> {
        let Some(value) = settings.get("tun_address_plan") else {
            return Ok(Self {
                ipv4: "172.19.0.1/30".into(),
                ipv6: if ipv6_available {
                    "fdfe:dcba:9876::1/126".into()
                } else {
                    String::new()
                },
                dns: Ipv4Addr::new(172, 19, 0, 2),
            });
        };
        ensure!(
            capable,
            "The installed MeowZ core cannot use a custom TUN address plan"
        );
        let raw: RawPlan = serde_json::from_value(value.clone())?;
        ensure!(
            raw.version == VERSION,
            "Unsupported TUN address plan version"
        );
        ensure!(
            (8..=30).contains(&raw.ipv4_prefix),
            "Invalid TUN IPv4 prefix"
        );
        let v4mask = u32::MAX << (32 - raw.ipv4_prefix);
        let network = u32::from(raw.ipv4_address) & v4mask;
        let broadcast = network | !v4mask;
        ensure!(
            [
                (0x0a00_0000, 0x0aff_ffff),
                (0xac10_0000, 0xac1f_ffff),
                (0xc0a8_0000, 0xc0a8_ffff)
            ]
            .into_iter()
            .any(|(first, last)| network >= first && broadcast <= last)
                && network.checked_add(1) == Some(u32::from(raw.ipv4_address))
                && network.checked_add(2) == Some(u32::from(raw.ipv4_dns)),
            "TUN IPv4 must use a private subnet with host +1 and DNS +2",
        );
        let ipv6 = match (raw.ipv6_address, raw.ipv6_prefix) {
            (None, None) => String::new(),
            (Some(address), Some(prefix)) => {
                ensure!(ipv6_available, "IPv6 is not enabled for this TUN");
                ensure!((7..=126).contains(&prefix), "Invalid TUN IPv6 prefix");
                let host = u128::from(address);
                let network = host & (u128::MAX << (128 - prefix));
                ensure!(
                    address.is_unique_local() && network.checked_add(1) == Some(host),
                    "TUN IPv6 must use a ULA subnet with host +1",
                );
                format!("{address}/{prefix}")
            }
            _ => anyhow::bail!("TUN IPv6 address and prefix must be set together"),
        };
        Ok(Self {
            ipv4: format!("{}/{}", raw.ipv4_address, raw.ipv4_prefix),
            ipv6,
            dns: raw.ipv4_dns,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn settings() -> Value {
        json!({"tun_address_plan": {
            "version": 1, "ipv4_address": "10.90.0.1", "ipv4_prefix": 24,
            "ipv4_dns": "10.90.0.2", "ipv6_address": "fd7b::1", "ipv6_prefix": 126
        }})
    }

    #[test]
    fn old_bundle_stays_on_legacy_defaults_and_rejects_unknown_plan() {
        let legacy = Plan::read(&json!({}), true, false).unwrap();
        assert_eq!(legacy.ipv4, "172.19.0.1/30");
        assert_eq!(legacy.ipv6, "fdfe:dcba:9876::1/126");
        assert!(Plan::read(&settings(), true, false).is_err());
    }

    #[test]
    fn attachment_uses_the_complete_effective_plan() {
        let mut settings = settings();
        let plan = Plan::read(&settings, true, true).unwrap();
        assert_eq!(plan.ipv4, "10.90.0.1/24");
        assert_eq!(plan.ipv6, "fd7b::1/126");
        assert_eq!(plan.dns.octets(), [10, 90, 0, 2]);
        assert!(Plan::read(&settings, false, true).is_err());
        let object = settings["tun_address_plan"].as_object_mut().unwrap();
        object.remove("ipv6_address");
        object.remove("ipv6_prefix");
        assert_eq!(Plan::read(&settings, false, true).unwrap().ipv6, "");
        settings["tun_address_plan"]["ipv4_dns"] = json!("10.90.1.2");
        assert!(Plan::read(&settings, false, true).is_err());
    }
}
