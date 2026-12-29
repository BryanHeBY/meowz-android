//! Pure-Rust profile stripping, override JSON codec, DNS block synthesis,
//! `TunAddressPlan` validation, and offline GeoIP lookup — matching
//! `core-contract` and `core/src/main/rust/meowz-android-ffi/`.

use std::collections::{BTreeMap, HashSet};
use std::fs::Metadata;
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use anyhow::{bail, ensure, Context, Result};
use indexmap::IndexMap;
use ipnet::{Ipv4Net, Ipv6Net};
use maxminddb::{Mmap, PathElement, Reader};
use meowz_config::DnsProxyChecks;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use url::Url;

use crate::protocol::{IpGeoDto, KsuSettingsDto};

pub const CN_NAMESERVERS: &[&str] = &["tcp://119.29.29.29", "tcp://223.5.5.5"];
const PROFILE_NODE_NAMESERVERS: &[&str] = &[
    "https://223.5.5.5/dns-query?h3=false",
    "https://120.53.53.53/dns-query?h3=false",
];
const NEUTRAL_NAMESERVERS: &[&str] = &["tcp://1.1.1.1", "tcp://8.8.8.8"];
const COUNTRY_DB: &str = "Country.mmdb";
const ASN_DB: &str = "GeoLite2-ASN.mmdb";

/// Order-preserving YAML value tree parsed/serialized via `serde-saphyr` 2.0.0.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum YamlVal {
    Null,
    Bool(bool),
    Int(i64),
    Uint(u64),
    Float(f64),
    Str(String),
    Seq(Vec<YamlVal>),
    Map(IndexMap<String, YamlVal>),
}

impl YamlVal {
    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Self::Bool(b) => Some(*b),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            Self::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }

    pub fn as_seq(&self) -> Option<&[YamlVal]> {
        match self {
            Self::Seq(s) => Some(s.as_slice()),
            _ => None,
        }
    }

    pub fn as_map(&self) -> Option<&IndexMap<String, YamlVal>> {
        match self {
            Self::Map(m) => Some(m),
            _ => None,
        }
    }

    pub fn as_map_mut(&mut self) -> Option<&mut IndexMap<String, YamlVal>> {
        match self {
            Self::Map(m) => Some(m),
            _ => None,
        }
    }

    pub fn is_null(&self) -> bool {
        matches!(self, Self::Null)
    }

    pub fn is_map(&self) -> bool {
        matches!(self, Self::Map(_))
    }
}

pub fn parse_yaml_mapping(yaml: &str) -> Result<IndexMap<String, YamlVal>> {
    let opts = serde_saphyr::options! {
        strict_booleans: false,
    };
    let value: YamlVal =
        serde_saphyr::from_str_with_options(yaml, opts).context("Invalid profile YAML")?;
    match value {
        YamlVal::Map(map) => Ok(map),
        _ => bail!("The profile must be a YAML mapping"),
    }
}

pub fn serialize_yaml_mapping(map: &IndexMap<String, YamlVal>) -> Result<String> {
    serde_saphyr::to_string(map).context("serializing runtime YAML")
}

/// Remove listener/controller keys managed by the daemon while preserving the
/// rest of the profile document in declaration order.
/// The TPROXY sniffer is a property of a flow, not a new listening socket.
/// Preserve it so boot and validation both honor the user's explicit opt-out.
pub fn strip_profile_map(yaml: &str) -> Result<IndexMap<String, YamlVal>> {
    let mut map = parse_yaml_mapping(yaml)?;
    for key in [
        "port",
        "socks-port",
        "tproxy-port",
        "mixed-port",
        "listeners",
        "subscriptions",
        "external-controller",
        "external-controller-tls",
    ] {
        map.shift_remove(key);
    }
    if !map.contains_key("connection-notes") {
        map.insert("connection-notes".into(), YamlVal::Bool(true));
    }
    Ok(map)
}

// -----------------------------------------------------------------------------
// ConfigurationOverride v1 codec & section boundaries
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Ipv6Override {
    #[default]
    Inherit,
    ForceOn,
    ForceOff,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum AppQuicOverride {
    #[default]
    Inherit,
    #[serde(rename = "BLOCK_UDP_443")]
    BlockUdp443,
    DoNotBlock,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FindProcessOverride {
    Off,
    Always,
}

impl FindProcessOverride {
    fn as_yaml_str(self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::Always => "always",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LogLevelOverride {
    Debug,
    Info,
    Warning,
    Error,
    Silent,
}

impl LogLevelOverride {
    fn as_yaml_str(self) -> &'static str {
        match self {
            Self::Debug => "debug",
            Self::Info => "info",
            Self::Warning => "warning",
            Self::Error => "error",
            Self::Silent => "silent",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CoreBehaviorOverride {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub unified_delay: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tcp_concurrent: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub find_process_mode: Option<FindProcessOverride>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub log_level: Option<LogLevelOverride>,
}

impl CoreBehaviorOverride {
    pub fn with_inherited(&self, global: &Self) -> Self {
        Self {
            unified_delay: self.unified_delay.or(global.unified_delay),
            tcp_concurrent: self.tcp_concurrent.or(global.tcp_concurrent),
            find_process_mode: self.find_process_mode.or(global.find_process_mode),
            log_level: self.log_level.or(global.log_level),
        }
    }

    fn is_empty(&self) -> bool {
        self.unified_delay.is_none()
            && self.tcp_concurrent.is_none()
            && self.find_process_mode.is_none()
            && self.log_level.is_none()
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DnsHostsOverride {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hosts: Option<BTreeMap<String, String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub use_hosts: Option<bool>,
}

impl DnsHostsOverride {
    pub fn with_inherited(&self, global: &Self) -> Self {
        Self {
            hosts: self.hosts.clone().or_else(|| global.hosts.clone()),
            use_hosts: self.use_hosts.or(global.use_hosts),
        }
    }

    fn is_empty(&self) -> bool {
        self.hosts.is_none() && self.use_hosts.is_none()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FakeIpFilterMode {
    Blacklist,
    Whitelist,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct FakeIpFilterOverride {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub patterns: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mode: Option<FakeIpFilterMode>,
}

impl FakeIpFilterOverride {
    pub fn with_inherited(&self, global: &Self) -> Self {
        Self {
            patterns: self.patterns.clone().or_else(|| global.patterns.clone()),
            mode: self.mode.or(global.mode),
        }
    }

    fn is_empty(&self) -> bool {
        self.patterns.is_none() && self.mode.is_none()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PolicyRowDto {
    pub pattern: String,
    pub transport: String,
    pub endpoint: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct NumericEndpointDto {
    pub transport: String,
    pub endpoint: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "mode", rename_all = "lowercase", deny_unknown_fields)]
pub enum FallbackOverrideDto {
    Disabled {},
    Replace {
        endpoints: Vec<NumericEndpointDto>,
        domains: Vec<String>,
        cidrs: Vec<String>,
        #[serde(
            default,
            rename = "geoIpCountry",
            skip_serializing_if = "Option::is_none"
        )]
        geoip_country: Option<String>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfigurationOverride {
    pub ipv6: Ipv6Override,
    pub app_quic: AppQuicOverride,
    pub core_behavior: CoreBehaviorOverride,
    pub dns_hosts: DnsHostsOverride,
    pub fake_ip_filter: FakeIpFilterOverride,
    pub nameserver_policy: Option<Vec<PolicyRowDto>>,
    pub dns_ipv6: Option<bool>,
    pub dns_fallback: Option<FallbackOverrideDto>,
    pub dns_bootstrap: Option<Vec<NumericEndpointDto>>,
    pub dns_hijacking: Option<bool>,
    pub mixed_port: Option<u16>,
}

impl Default for ConfigurationOverride {
    fn default() -> Self {
        Self {
            ipv6: Ipv6Override::Inherit,
            app_quic: AppQuicOverride::Inherit,
            core_behavior: CoreBehaviorOverride::default(),
            dns_hosts: DnsHostsOverride::default(),
            fake_ip_filter: FakeIpFilterOverride::default(),
            nameserver_policy: None,
            dns_ipv6: None,
            dns_fallback: None,
            dns_bootstrap: None,
            dns_hijacking: None,
            mixed_port: None,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct RawConfigurationOverride {
    version: u32,
    #[serde(default)]
    ipv6: Ipv6Override,
    #[serde(default)]
    app_quic: AppQuicOverride,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    core_behavior: Option<CoreBehaviorOverride>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dns_hosts: Option<DnsHostsOverride>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    fake_ip_filter: Option<FakeIpFilterOverride>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    nameserver_policy: Option<Vec<PolicyRowDto>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dns_ipv6: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dns_fallback: Option<FallbackOverrideDto>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dns_bootstrap: Option<Vec<NumericEndpointDto>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dns_hijacking: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    mixed_port: Option<u16>,
}

impl ConfigurationOverride {
    pub fn decode(text: &str) -> Result<Self> {
        let trimmed = text.trim_start();
        if !trimmed.starts_with('{') {
            let lines: Vec<&str> = text.trim_end().lines().collect();
            ensure!(lines.len() <= 2, "unknown legacy override format");
            let ipv6 = match lines.first().copied().unwrap_or("") {
                "" | "INHERIT" => Ipv6Override::Inherit,
                "FORCE_ON" => Ipv6Override::ForceOn,
                "FORCE_OFF" => Ipv6Override::ForceOff,
                other => bail!("invalid legacy ipv6 override: {other}"),
            };
            let app_quic = match lines.get(1).copied().unwrap_or("") {
                "" | "INHERIT" => AppQuicOverride::Inherit,
                "BLOCK_UDP_443" => AppQuicOverride::BlockUdp443,
                "DO_NOT_BLOCK" => AppQuicOverride::DoNotBlock,
                other => bail!("invalid legacy appQuic override: {other}"),
            };
            return Ok(Self {
                ipv6,
                app_quic,
                ..Self::default()
            });
        }
        let raw: RawConfigurationOverride =
            serde_json::from_str(text).context("Cannot read configuration override")?;
        ensure!(raw.version == 1, "unsupported override version");
        if let Some(patterns) = raw
            .fake_ip_filter
            .as_ref()
            .and_then(|f| f.patterns.as_ref())
        {
            validate_fake_ip_patterns(patterns)?;
        }
        Ok(Self {
            ipv6: raw.ipv6,
            app_quic: raw.app_quic,
            core_behavior: raw.core_behavior.unwrap_or_default(),
            dns_hosts: raw.dns_hosts.unwrap_or_default(),
            fake_ip_filter: raw.fake_ip_filter.unwrap_or_default(),
            nameserver_policy: raw.nameserver_policy,
            dns_ipv6: raw.dns_ipv6,
            dns_fallback: raw.dns_fallback,
            dns_bootstrap: raw.dns_bootstrap,
            dns_hijacking: raw.dns_hijacking,
            mixed_port: raw.mixed_port,
        })
    }

    pub fn encode(&self) -> Result<String> {
        if let Some(ref patterns) = self.fake_ip_filter.patterns {
            validate_fake_ip_patterns(patterns)?;
        }
        let raw = RawConfigurationOverride {
            version: 1,
            ipv6: self.ipv6,
            app_quic: self.app_quic,
            core_behavior: (!self.core_behavior.is_empty()).then(|| self.core_behavior.clone()),
            dns_hosts: (!self.dns_hosts.is_empty()).then(|| self.dns_hosts.clone()),
            fake_ip_filter: (!self.fake_ip_filter.is_empty()).then(|| self.fake_ip_filter.clone()),
            nameserver_policy: self.nameserver_policy.clone(),
            dns_ipv6: self.dns_ipv6,
            dns_fallback: self.dns_fallback.clone(),
            dns_bootstrap: self.dns_bootstrap.clone(),
            dns_hijacking: self.dns_hijacking,
            mixed_port: self.mixed_port,
        };
        Ok(format!("{}\n", serde_json::to_string(&raw)?))
    }

    pub fn with_inherited(&self, global: &Self) -> Self {
        Self {
            ipv6: if self.ipv6 == Ipv6Override::Inherit {
                global.ipv6
            } else {
                self.ipv6
            },
            app_quic: if self.app_quic == AppQuicOverride::Inherit {
                global.app_quic
            } else {
                self.app_quic
            },
            core_behavior: self.core_behavior.with_inherited(&global.core_behavior),
            dns_hosts: self.dns_hosts.with_inherited(&global.dns_hosts),
            fake_ip_filter: self.fake_ip_filter.with_inherited(&global.fake_ip_filter),
            nameserver_policy: self
                .nameserver_policy
                .clone()
                .or_else(|| global.nameserver_policy.clone()),
            dns_ipv6: self.dns_ipv6.or(global.dns_ipv6),
            dns_fallback: self
                .dns_fallback
                .clone()
                .or_else(|| global.dns_fallback.clone()),
            dns_bootstrap: self
                .dns_bootstrap
                .clone()
                .or_else(|| global.dns_bootstrap.clone()),
            dns_hijacking: self.dns_hijacking.or(global.dns_hijacking),
            mixed_port: self.mixed_port.or(global.mixed_port),
        }
    }

    pub fn dns_wire_override(&self) -> Result<NameserverPolicyOverride> {
        let mut obj = serde_json::Map::new();
        if let Some(ref rows) = self.nameserver_policy {
            obj.insert("nameserverPolicy".into(), serde_json::to_value(rows)?);
        }
        if let Some(ipv6) = self.dns_ipv6 {
            obj.insert("ipv6".into(), serde_json::Value::Bool(ipv6));
        }
        if let Some(ref fallback) = self.dns_fallback {
            obj.insert("fallback".into(), serde_json::to_value(fallback)?);
        }
        if let Some(ref bootstrap) = self.dns_bootstrap {
            obj.insert("bootstrap".into(), serde_json::to_value(bootstrap)?);
        }
        if obj.is_empty() {
            return Ok(NameserverPolicyOverride::default());
        }
        if obj.len() == 1 && obj.contains_key("nameserverPolicy") {
            let wire = serde_json::to_string(obj.get("nameserverPolicy").unwrap())?;
            return NameserverPolicyOverride::decode(&wire);
        }
        let wire = serde_json::to_string(&serde_json::Value::Object(obj))?;
        NameserverPolicyOverride::decode(&wire)
    }

    pub fn intercepts_plain_dns(&self) -> bool {
        self.dns_hijacking.unwrap_or(true)
    }

    pub fn blocks_app_udp_443(&self) -> bool {
        self.app_quic == AppQuicOverride::BlockUdp443
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OverrideSection {
    Main,
    Core,
    Hosts,
    FakeIp,
    NameserverPolicy,
    DnsIpv6,
    DnsFallback,
    DnsBootstrap,
    Mixed,
}

impl OverrideSection {
    pub fn parse(name: &str) -> Result<Self> {
        match name.trim() {
            "MAIN" => Ok(Self::Main),
            "CORE" => Ok(Self::Core),
            "HOSTS" => Ok(Self::Hosts),
            "FAKE_IP" => Ok(Self::FakeIp),
            "NAMESERVER_POLICY" => Ok(Self::NameserverPolicy),
            "DNS_IPV6" => Ok(Self::DnsIpv6),
            "DNS_FALLBACK" => Ok(Self::DnsFallback),
            "DNS_BOOTSTRAP" => Ok(Self::DnsBootstrap),
            "MIXED" => Ok(Self::Mixed),
            other => bail!("unknown override section: {other}"),
        }
    }

    pub fn patch(
        self,
        target: &ConfigurationOverride,
        source: &ConfigurationOverride,
    ) -> ConfigurationOverride {
        let mut out = target.clone();
        match self {
            Self::Main => {
                out.ipv6 = source.ipv6;
                out.app_quic = source.app_quic;
                out.dns_hijacking = source.dns_hijacking;
            }
            Self::Core => out.core_behavior = source.core_behavior.clone(),
            Self::Hosts => out.dns_hosts = source.dns_hosts.clone(),
            Self::FakeIp => out.fake_ip_filter = source.fake_ip_filter.clone(),
            Self::NameserverPolicy => out.nameserver_policy = source.nameserver_policy.clone(),
            Self::DnsIpv6 => out.dns_ipv6 = source.dns_ipv6,
            Self::DnsFallback => out.dns_fallback = source.dns_fallback.clone(),
            Self::DnsBootstrap => out.dns_bootstrap = source.dns_bootstrap.clone(),
            Self::Mixed => out.mixed_port = source.mixed_port,
        }
        out
    }

    pub fn matches(self, left: &ConfigurationOverride, right: &ConfigurationOverride) -> bool {
        &self.patch(right, left) == right
    }
}

fn validate_fake_ip_patterns(patterns: &[String]) -> Result<()> {
    ensure!(patterns.len() <= 256, "too many filter patterns");
    let mut seen = HashSet::new();
    for pattern in patterns {
        let domain = pattern.strip_prefix("+.").unwrap_or(pattern);
        ensure!(
            seen.insert(pattern.as_str()) && valid_lowercase_domain(domain),
            "invalid Fake-IP filter pattern: {pattern}"
        );
    }
    Ok(())
}

fn valid_lowercase_domain(domain: &str) -> bool {
    !domain.is_empty()
        && domain.len() <= 253
        && domain.split('.').all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
        })
}

fn valid_hostname(host: &str) -> bool {
    if host.parse::<IpAddr>().is_ok() {
        return true;
    }
    let host = host.strip_suffix('.').unwrap_or(host);
    !host.is_empty()
        && host.len() <= 253
        && !(host.contains('.') && host.bytes().all(|b| b.is_ascii_digit() || b == b'.'))
        && host.split('.').all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

// -----------------------------------------------------------------------------
// DNS overrides & policy overrides
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DnsIssue {
    InvalidSettings,
    ProfileChanged,
    Pending,
    ProfileUnavailable,
    ProxyUnavailable,
    SplitUnavailable,
    ResolverRejected,
    GeoIpUnavailable,
    SaveFailed,
}

impl DnsIssue {
    pub fn as_wire(self) -> &'static str {
        match self {
            Self::InvalidSettings => "INVALID_SETTINGS",
            Self::ProfileChanged => "PROFILE_CHANGED",
            Self::Pending => "PENDING",
            Self::ProfileUnavailable => "PROFILE_UNAVAILABLE",
            Self::ProxyUnavailable => "PROXY_UNAVAILABLE",
            Self::SplitUnavailable => "SPLIT_UNAVAILABLE",
            Self::ResolverRejected => "RESOLVER_REJECTED",
            Self::GeoIpUnavailable => "GEOIP_UNAVAILABLE",
            Self::SaveFailed => "SAVE_FAILED",
        }
    }
}

impl std::fmt::Display for DnsIssue {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_wire())
    }
}

impl std::error::Error for DnsIssue {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DnsUpstreams {
    Inherit,
    Profile,
    Builtin,
    Cn,
    Split { proxy: String },
    Custom(Vec<Upstream>),
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Upstream {
    transport: DnsTransport,
    endpoint: String,
    egress: DnsEgress,
    #[serde(default)]
    proxy: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum DnsTransport {
    Udp,
    Tcp,
    Tls,
    Https,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum DnsEgress {
    Direct,
    Proxy,
}

impl DnsUpstreams {
    pub fn decode_scoped(wire: &str) -> Result<(Self, Option<i64>)> {
        if wire.trim().is_empty() {
            return Ok((Self::Inherit, None));
        }
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields, rename_all = "camelCase")]
        struct Preference {
            version: u8,
            mode: String,
            #[serde(default)]
            split_proxy: String,
            #[serde(default)]
            upstreams: Vec<Upstream>,
            profile_id: Option<i64>,
        }
        ensure!(wire.len() <= 16_384, "DNS preference is too large");
        let pref: Preference =
            serde_json::from_str(wire).map_err(|_| anyhow::anyhow!("Invalid DNS preference"))?;
        ensure!(pref.version == 1, "Unsupported DNS preference version");
        let mode = match pref.mode.as_str() {
            "inherit" => Self::Inherit,
            "profile" => Self::Profile,
            "builtin" => Self::Builtin,
            "cn" => Self::Cn,
            "split" => {
                validate_proxy_name(&pref.split_proxy)?;
                Self::Split {
                    proxy: pref.split_proxy,
                }
            }
            "custom" => {
                ensure!(
                    (1..=6).contains(&pref.upstreams.len()),
                    "Enter between one and six DNS upstreams"
                );
                for (index, upstream) in pref.upstreams.iter().enumerate() {
                    upstream
                        .entry()
                        .map_err(|e| anyhow::anyhow!("DNS upstream {}: {e}", index + 1))?;
                }
                Self::Custom(pref.upstreams)
            }
            _ => bail!("Unknown DNS mode"),
        };
        Ok((mode, pref.profile_id))
    }

    pub fn require_scope(&self, owner: Option<i64>, selected: i64) -> Result<()> {
        if self.requires_profile() {
            let owner = owner.filter(|&id| id > 0).ok_or(DnsIssue::Pending)?;
            if owner != selected {
                bail!(DnsIssue::ProfileUnavailable);
            }
        }
        Ok(())
    }

    pub fn requires_profile(&self) -> bool {
        self.proxy_targets().next().is_some()
    }

    pub fn mode_str(&self) -> &'static str {
        match self {
            Self::Inherit => "inherit",
            Self::Profile => "profile",
            Self::Builtin => "builtin",
            Self::Cn => "cn",
            Self::Split { .. } => "split",
            Self::Custom(_) => "custom",
        }
    }

    fn proxy_targets(&self) -> impl Iterator<Item = (&str, bool)> {
        let split = match self {
            Self::Split { proxy } => Some((proxy.as_str(), false)),
            _ => None,
        };
        let custom = match self {
            Self::Custom(upstreams) => upstreams.as_slice(),
            _ => &[],
        };
        split.into_iter().chain(custom.iter().filter_map(|server| {
            (server.egress == DnsEgress::Proxy)
                .then_some((server.proxy.as_str(), server.transport == DnsTransport::Udp))
        }))
    }
}

fn validate_proxy_name(proxy: &str) -> Result<()> {
    ensure!(
        !proxy.is_empty()
            && proxy.len() <= 256
            && proxy.trim() == proxy
            && !proxy.chars().any(char::is_control),
        "Enter the exact proxy node name"
    );
    Ok(())
}

fn proxy_parameter(proxy: &str) -> String {
    use std::fmt::Write;
    let mut encoded = String::new();
    for byte in proxy.bytes() {
        let _ = write!(encoded, "%{byte:02X}");
    }
    encoded
}

impl Upstream {
    fn entry(&self) -> Result<String> {
        let endpoint = self.endpoint.as_str();
        ensure!(
            !endpoint.is_empty()
                && endpoint.len() <= 512
                && endpoint.is_ascii()
                && !endpoint
                    .bytes()
                    .any(|b| b.is_ascii_control() || b.is_ascii_whitespace())
                && !endpoint.contains(['@', '?', '#', '\\']),
            "Enter a hostname or IP, optionally with a port or DoH path"
        );
        let (authority, path) = endpoint.split_once('/').unwrap_or((endpoint, ""));
        if self.transport != DnsTransport::Https && authority != endpoint {
            bail!("Only DoH accepts a path");
        }
        ensure!(
            !path
                .bytes()
                .any(|b| !b.is_ascii_alphanumeric() && !b"-._~!$&'()*+,;=:/%".contains(&b))
                && !path.match_indices('%').any(|(i, _)| {
                    path.as_bytes()
                        .get(i + 1..i + 3)
                        .is_none_or(|digits| !digits.iter().all(u8::is_ascii_hexdigit))
                }),
            "Invalid DoH path"
        );
        let scheme = match self.transport {
            DnsTransport::Udp => "udp",
            DnsTransport::Tcp => "tcp",
            DnsTransport::Tls => "tls",
            DnsTransport::Https => "https",
        };
        let mut entry = format!("{scheme}://{endpoint}");
        let url = Url::parse(&entry).map_err(|_| anyhow::anyhow!("Invalid DNS host or port"))?;
        match url.host() {
            Some(url::Host::Domain(host)) if !valid_hostname(host) => bail!("Invalid DNS hostname"),
            None => bail!("Invalid DNS host or port"),
            _ if url.port() == Some(0) || authority.ends_with(':') => bail!("Invalid DNS port"),
            _ => {}
        }
        if self.egress == DnsEgress::Proxy {
            validate_proxy_name(&self.proxy)?;
            if matches!(self.transport, DnsTransport::Udp | DnsTransport::Tcp) {
                entry.push('#');
                entry.push_str(&self.proxy);
            } else {
                entry.push_str("?proxy=");
                entry.push_str(&proxy_parameter(&self.proxy));
            }
        }
        if self.transport == DnsTransport::Https {
            entry.push_str(if self.egress == DnsEgress::Proxy {
                "&h3=false"
            } else {
                "?h3=false"
            });
        }
        Ok(entry)
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct NameserverPolicyOverride {
    rows: Option<Vec<(String, String)>>,
    dns_ipv6: Option<bool>,
    fallback: Option<Fallback>,
    bootstrap: Option<Vec<String>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
enum Fallback {
    Disabled,
    Replace {
        upstreams: Vec<String>,
        domains: Vec<String>,
        cidrs: Vec<String>,
        geoip_country: Option<String>,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct PolicySnapshot {
    nameserver_policy: Option<Vec<RawPolicyRow>>,
    #[serde(default)]
    ipv6: Option<bool>,
    #[serde(default)]
    fallback: Option<RawFallback>,
    #[serde(default)]
    bootstrap: Option<Vec<RawEndpoint>>,
}

#[derive(Deserialize)]
#[serde(tag = "mode", rename_all = "lowercase", deny_unknown_fields)]
enum RawFallback {
    Disabled {},
    Replace {
        endpoints: Vec<RawEndpoint>,
        domains: Vec<String>,
        cidrs: Vec<String>,
        #[serde(default, rename = "geoIpCountry")]
        geoip_country: Option<String>,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawEndpoint {
    transport: PolicyTransport,
    endpoint: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawPolicyRow {
    pattern: String,
    transport: PolicyTransport,
    endpoint: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "UPPERCASE")]
enum PolicyTransport {
    Udp,
    Tcp,
}

impl NameserverPolicyOverride {
    pub fn decode(wire: &str) -> Result<Self> {
        if wire.trim().is_empty() || wire.trim() == "null" {
            return Ok(Self::default());
        }
        ensure!(wire.len() <= 16_384, "DNS policy exceeds size limit");
        let (rows, dns_ipv6, fallback, bootstrap) = if wire.trim_start().starts_with('{') {
            let snapshot: PolicySnapshot =
                serde_json::from_str(wire).context("invalid DNS snapshot")?;
            let fallback = snapshot.fallback.map(validate_raw_fallback).transpose()?;
            let bootstrap = snapshot.bootstrap.map(validate_numeric_pool).transpose()?;
            (
                snapshot.nameserver_policy,
                snapshot.ipv6,
                fallback,
                bootstrap,
            )
        } else {
            (
                serde_json::from_str::<Option<Vec<RawPolicyRow>>>(wire)
                    .context("invalid DNS policy")?,
                None,
                None,
                None,
            )
        };
        let rows = match rows {
            None => None,
            Some(rows) => {
                ensure!(rows.len() <= 32, "DNS policy exceeds row limit");
                let mut patterns = HashSet::new();
                let mut validated = Vec::with_capacity(rows.len());
                for row in rows {
                    let domain = row.pattern.strip_prefix("+.").unwrap_or(&row.pattern);
                    ensure!(
                        valid_lowercase_domain(domain) && patterns.insert(row.pattern.clone()),
                        "invalid DNS policy pattern"
                    );
                    validated.push((row.pattern, numeric_upstream(row.transport, &row.endpoint)?));
                }
                Some(validated)
            }
        };
        Ok(Self {
            rows,
            dns_ipv6,
            fallback,
            bootstrap,
        })
    }

    pub fn uses_prepared_geoip(&self) -> bool {
        matches!(
            &self.fallback,
            Some(Fallback::Replace {
                geoip_country: Some(_),
                ..
            })
        )
    }

    fn apply_fallback(&self, dns: &mut IndexMap<String, YamlVal>) {
        let Some(fallback) = &self.fallback else {
            return;
        };
        dns.shift_remove("fallback");
        dns.shift_remove("fallback-filter");
        if let Fallback::Replace {
            upstreams,
            domains,
            cidrs,
            geoip_country,
        } = fallback
        {
            let to_seq =
                |items: &[String]| YamlVal::Seq(items.iter().cloned().map(YamlVal::Str).collect());
            dns.insert("fallback".into(), to_seq(upstreams));
            let mut filter = IndexMap::new();
            filter.insert("geoip".into(), YamlVal::Bool(geoip_country.is_some()));
            filter.insert("domain".into(), to_seq(domains));
            filter.insert("ipcidr".into(), to_seq(cidrs));
            if let Some(country) = geoip_country {
                filter.insert("geoip-code".into(), YamlVal::Str(country.clone()));
            }
            dns.insert("fallback-filter".into(), YamlVal::Map(filter));
        }
    }

    fn apply(&self, dns: &mut IndexMap<String, YamlVal>) {
        if let Some(bootstrap) = &self.bootstrap {
            dns.insert(
                "default-nameserver".into(),
                YamlVal::Seq(bootstrap.iter().cloned().map(YamlVal::Str).collect()),
            );
        }
        if let Some(ipv6) = self.dns_ipv6 {
            dns.insert("ipv6".into(), YamlVal::Bool(ipv6));
        }
        if let Some(rows) = &self.rows {
            let mut policy = IndexMap::new();
            for (pattern, target) in rows {
                policy.insert(pattern.clone(), YamlVal::Str(target.clone()));
            }
            dns.insert("nameserver-policy".into(), YamlVal::Map(policy));
        }
    }
}

fn validate_raw_fallback(raw: RawFallback) -> Result<Fallback> {
    let RawFallback::Replace {
        endpoints,
        domains,
        cidrs,
        geoip_country,
    } = raw
    else {
        return Ok(Fallback::Disabled);
    };
    ensure!(
        domains.len() <= 8 && cidrs.len() <= 16,
        "too many DNS fallback filters"
    );
    ensure!(
        geoip_country
            .as_ref()
            .is_none_or(|code| code.len() == 2 && code.bytes().all(|c| c.is_ascii_uppercase())),
        "invalid fallback GeoIP country"
    );
    let upstreams = validate_numeric_pool(endpoints)?;
    let mut seen = HashSet::new();
    for domain in &domains {
        ensure!(
            valid_lowercase_domain(domain.strip_prefix("+.").unwrap_or(domain))
                && seen.insert(domain.as_str()),
            "invalid or duplicate DNS fallback domain"
        );
    }
    for cidr in &cidrs {
        ensure!(
            cidr.parse::<Ipv4Net>().is_ok() || cidr.parse::<Ipv6Net>().is_ok(),
            "invalid DNS fallback CIDR: {cidr}"
        );
    }
    Ok(Fallback::Replace {
        upstreams,
        domains,
        cidrs,
        geoip_country,
    })
}

fn validate_numeric_pool(endpoints: Vec<RawEndpoint>) -> Result<Vec<String>> {
    ensure!(
        (1..=8).contains(&endpoints.len()),
        "invalid DNS upstream count"
    );
    let mut seen = HashSet::new();
    let mut out = Vec::with_capacity(endpoints.len());
    for endpoint in endpoints {
        let formatted = numeric_upstream(endpoint.transport, &endpoint.endpoint)?;
        ensure!(seen.insert(formatted.clone()), "duplicate DNS upstream");
        out.push(formatted);
    }
    Ok(out)
}

fn numeric_upstream(transport: PolicyTransport, endpoint: &str) -> Result<String> {
    ensure!(
        !endpoint.contains('%'),
        "scoped DNS policy endpoints are unsupported"
    );
    let addr = endpoint
        .parse::<SocketAddr>()
        .context("DNS policy requires a numeric address and port")?;
    ensure!(addr.port() != 0, "invalid DNS policy port");
    let ip = addr.ip();
    ensure!(
        !ip.is_unspecified()
            && !ip.is_multicast()
            && match ip {
                IpAddr::V4(v4) => !v4.is_broadcast(),
                IpAddr::V6(v6) => {
                    (v6.segments()[0] & 0xffc0) != 0xfe80 && v6.to_ipv4_mapped().is_none()
                }
            },
        "invalid DNS policy address"
    );
    let scheme = match transport {
        PolicyTransport::Udp => "udp",
        PolicyTransport::Tcp => "tcp",
    };
    Ok(format!("{scheme}://{addr}"))
}

fn fake_ip_filter_mode_supported(mode: Option<&YamlVal>) -> bool {
    mode.is_none_or(|m| {
        m.is_null()
            || matches!(
                m.as_str(),
                Some("blacklist" | "black-list" | "whitelist" | "white-list")
            )
    })
}

fn has_list(dns: &IndexMap<String, YamlVal>, key: &str) -> bool {
    match dns.get(key) {
        None | Some(YamlVal::Null) => false,
        Some(YamlVal::Seq(list)) => !list.is_empty(),
        Some(_) => true,
    }
}

fn set_str_list(
    dns: &mut IndexMap<String, YamlVal>,
    key: &str,
    entries: impl IntoIterator<Item = impl Into<String>>,
) {
    dns.insert(
        key.into(),
        YamlVal::Seq(
            entries
                .into_iter()
                .map(|s| YamlVal::Str(s.into()))
                .collect(),
        ),
    );
}

pub fn engine_dns_block(
    profile: Option<YamlVal>,
    mode: &DnsUpstreams,
    policy: &NameserverPolicyOverride,
) -> Result<IndexMap<String, YamlVal>> {
    let mut dns = match (mode, profile) {
        (DnsUpstreams::Builtin, profile) => {
            let mut dns = IndexMap::new();
            if let Some(enabled) = profile
                .as_ref()
                .and_then(YamlVal::as_map)
                .and_then(|m| m.get("use-hosts"))
                .and_then(YamlVal::as_bool)
            {
                dns.insert("use-hosts".into(), YamlVal::Bool(enabled));
            }
            let filter_mode = profile
                .as_ref()
                .and_then(YamlVal::as_map)
                .and_then(|m| m.get("fake-ip-filter-mode"));
            let filter = profile
                .as_ref()
                .and_then(YamlVal::as_map)
                .and_then(|m| m.get("fake-ip-filter"));
            if fake_ip_filter_mode_supported(filter_mode) {
                if let Some(filter) = filter {
                    dns.insert("fake-ip-filter".into(), filter.clone());
                }
                if let Some(fm) = filter_mode {
                    dns.insert("fake-ip-filter-mode".into(), fm.clone());
                }
            }
            dns
        }
        (_, None | Some(YamlVal::Null)) => IndexMap::new(),
        (_, Some(YamlVal::Map(dns))) => dns,
        _ => bail!("The profile DNS section must be a mapping"),
    };

    dns.insert("enable".into(), YamlVal::Bool(true));
    dns.insert("listen".into(), YamlVal::Str(String::new()));
    dns.insert("enhanced-mode".into(), YamlVal::Str("fake-ip".into()));
    dns.insert("fake-ip-range".into(), YamlVal::Str("28.0.0.0/8".into()));
    policy.apply_fallback(&mut dns);

    match mode {
        DnsUpstreams::Builtin => {
            set_str_list(&mut dns, "nameserver", CN_NAMESERVERS.iter().copied());
            set_str_list(
                &mut dns,
                "default-nameserver",
                CN_NAMESERVERS.iter().copied(),
            );
        }
        DnsUpstreams::Cn => {
            set_str_list(&mut dns, "nameserver", CN_NAMESERVERS.iter().copied());
        }
        DnsUpstreams::Split { proxy } => {
            if has_list(&dns, "fallback")
                || dns
                    .get("direct-nameserver-follow-policy")
                    .and_then(YamlVal::as_bool)
                    == Some(true)
            {
                bail!("Split DNS conflicts with the profile DNS fallback or DIRECT policy");
            }
            set_str_list(
                &mut dns,
                "nameserver",
                [format!(
                    "https://1.1.1.1/dns-query#cloudflare-dns.com?proxy={}&h3=false",
                    proxy_parameter(proxy)
                )],
            );
            set_str_list(
                &mut dns,
                "direct-nameserver",
                CN_NAMESERVERS.iter().copied(),
            );
            set_str_list(
                &mut dns,
                "default-nameserver",
                NEUTRAL_NAMESERVERS.iter().copied(),
            );
            set_str_list(
                &mut dns,
                "proxy-server-nameserver",
                NEUTRAL_NAMESERVERS.iter().copied(),
            );
        }
        DnsUpstreams::Custom(upstreams) => {
            let entries = upstreams
                .iter()
                .map(Upstream::entry)
                .collect::<Result<Vec<_>>>()?;
            set_str_list(&mut dns, "nameserver", entries);
        }
        DnsUpstreams::Inherit | DnsUpstreams::Profile => {}
    }

    let missing_main = !has_list(&dns, "nameserver");
    for key in ["nameserver", "default-nameserver"] {
        if !has_list(&dns, key) {
            set_str_list(&mut dns, key, NEUTRAL_NAMESERVERS.iter().copied());
        }
    }
    if matches!(mode, DnsUpstreams::Inherit | DnsUpstreams::Profile) {
        if !dns.contains_key("proxy-server-nameserver")
            && !dns.contains_key("proxy-server-nameserver-policy")
        {
            set_str_list(
                &mut dns,
                "proxy-server-nameserver",
                PROFILE_NODE_NAMESERVERS.iter().copied(),
            );
        }
    } else if (missing_main || mode.requires_profile())
        && !has_list(&dns, "proxy-server-nameserver")
    {
        set_str_list(
            &mut dns,
            "proxy-server-nameserver",
            NEUTRAL_NAMESERVERS.iter().copied(),
        );
    }
    policy.apply(&mut dns);
    Ok(dns)
}

#[derive(Clone)]
pub struct EffectiveRuntimeFlags {
    pub dns_hijacking: bool,
    pub block_udp_443: bool,
    pub ipv6_enabled: bool,
    pub fake_ip_v4: Option<Ipv4Net>,
    pub fake_ip_v6: Option<Ipv6Net>,
    pub require_geoip: bool,
    pub dns_proxy_checks: DnsProxyChecks,
}

#[path = "../../core-contract/src/main/rust/mixed_policy.rs"]
pub(crate) mod mixed_policy;

pub(crate) fn mixed_profile_port(yaml: &str) -> Result<Option<u16>> {
    let map = parse_yaml_mapping(yaml)?;
    mixed_port_from_map(&map)
}

fn mixed_port_from_map(map: &IndexMap<String, YamlVal>) -> Result<Option<u16>> {
    map.get("mixed-port")
        .map(|value| match value {
            YamlVal::Int(port) => u16::try_from(*port).context("mixed-port out of range"),
            YamlVal::Uint(port) => u16::try_from(*port).context("mixed-port out of range"),
            _ => bail!("mixed-port must be an integer between 0 and 65535"),
        })
        .transpose()
}

pub fn prepare_runtime_yaml(
    profile_yaml: &str,
    effective_override: &ConfigurationOverride,
    dns_mode: &DnsUpstreams,
    settings: &KsuSettingsDto,
) -> Result<(String, EffectiveRuntimeFlags)> {
    let mut map = strip_profile_map(profile_yaml)?;

    match effective_override.ipv6 {
        Ipv6Override::Inherit => {}
        Ipv6Override::ForceOn => {
            map.insert("ipv6".into(), YamlVal::Bool(true));
        }
        Ipv6Override::ForceOff => {
            map.insert("ipv6".into(), YamlVal::Bool(false));
        }
    }
    if let Some(unified_delay) = effective_override.core_behavior.unified_delay {
        map.insert("unified-delay".into(), YamlVal::Bool(unified_delay));
    }
    if let Some(tcp_concurrent) = effective_override.core_behavior.tcp_concurrent {
        map.insert("tcp-concurrent".into(), YamlVal::Bool(tcp_concurrent));
    }
    if let Some(fpm) = effective_override.core_behavior.find_process_mode {
        map.insert(
            "find-process-mode".into(),
            YamlVal::Str(fpm.as_yaml_str().into()),
        );
    }
    if let Some(log_level) = effective_override.core_behavior.log_level {
        map.insert(
            "log-level".into(),
            YamlVal::Str(log_level.as_yaml_str().into()),
        );
    }
    if let Some(ref hosts) = effective_override.dns_hosts.hosts {
        let mut hosts_map = IndexMap::new();
        for (name, ip) in hosts {
            ensure!(valid_lowercase_domain(name), "invalid host name: {name}");
            let _: IpAddr = ip
                .parse()
                .with_context(|| format!("invalid host IP: {ip}"))?;
            hosts_map.insert(name.clone(), YamlVal::Str(ip.clone()));
        }
        map.insert("hosts".into(), YamlVal::Map(hosts_map));
    }
    if let Some(ref route_mode) = settings.route_mode {
        map.insert("mode".into(), YamlVal::Str(route_mode.clone()));
    }

    let profile_dns = map.shift_remove("dns");
    let policy = effective_override.dns_wire_override()?;
    let mut dns = engine_dns_block(profile_dns, dns_mode, &policy)?;

    if let Some(use_hosts) = effective_override.dns_hosts.use_hosts {
        dns.insert("use-hosts".into(), YamlVal::Bool(use_hosts));
    }
    if let Some(ref patterns) = effective_override.fake_ip_filter.patterns {
        validate_fake_ip_patterns(patterns)?;
        set_str_list(&mut dns, "fake-ip-filter", patterns.iter().cloned());
    }
    if let Some(fm) = effective_override.fake_ip_filter.mode {
        let wire = match fm {
            FakeIpFilterMode::Blacklist => "blacklist",
            FakeIpFilterMode::Whitelist => "whitelist",
        };
        dns.insert("fake-ip-filter-mode".into(), YamlVal::Str(wire.into()));
    }

    let fake_ip_v4 = dns
        .get("fake-ip-range")
        .and_then(YamlVal::as_str)
        .and_then(|s| s.parse::<Ipv4Net>().ok());
    let fake_ip_v6 = dns
        .get("fake-ip-range6")
        .and_then(YamlVal::as_str)
        .and_then(|s| s.parse::<Ipv6Net>().ok());

    map.insert("dns".into(), YamlVal::Map(dns));
    let ipv6_enabled = map.get("ipv6").and_then(YamlVal::as_bool).unwrap_or(false);
    let yaml = serialize_yaml_mapping(&map)?;

    let flags = EffectiveRuntimeFlags {
        dns_hijacking: effective_override.intercepts_plain_dns(),
        block_udp_443: effective_override.blocks_app_udp_443(),
        ipv6_enabled,
        fake_ip_v4,
        fake_ip_v6,
        require_geoip: policy.uses_prepared_geoip(),
        dns_proxy_checks: if dns_mode.requires_profile() {
            DnsProxyChecks::Primary
        } else {
            DnsProxyChecks::None
        },
    };
    Ok((yaml, flags))
}

pub fn preview_profile_overrides(yaml: &str) -> Result<String> {
    let map = parse_yaml_mapping(yaml)?;
    let ipv6 = map.get("ipv6").and_then(YamlVal::as_bool);
    let unified_delay = map
        .get("unified-delay")
        .and_then(YamlVal::as_bool)
        .unwrap_or(false);
    let tcp_concurrent = map
        .get("tcp-concurrent")
        .and_then(YamlVal::as_bool)
        .unwrap_or(true);
    let log_level = match map
        .get("log-level")
        .and_then(YamlVal::as_str)
        .map(str::to_ascii_lowercase)
        .as_deref()
    {
        Some("debug") => "debug",
        Some("warning" | "warn") => "warning",
        Some("error") => "error",
        Some("silent") => "silent",
        _ => "info",
    };
    let find_process_mode = if map
        .get("find-process-mode")
        .and_then(YamlVal::as_str)
        .is_some_and(|m| m.eq_ignore_ascii_case("off"))
    {
        "off"
    } else {
        "always"
    };
    Ok(serde_json::json!({
        "ipv6": ipv6,
        "unifiedDelay": unified_delay,
        "tcpConcurrent": tcp_concurrent,
        "logLevel": log_level,
        "findProcessMode": find_process_mode,
        "mixedPort": mixed_profile_port(yaml)?,
    })
    .to_string())
}

// -----------------------------------------------------------------------------
// TunAddressPlan
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunAddressPlan {
    pub ipv4_subnet: Ipv4Net,
    pub ipv6_subnet: Ipv6Net,
    pub ipv4_address: Ipv4Addr,
    pub ipv4_dns: Ipv4Addr,
    pub ipv6_address: Ipv6Addr,
}

impl Default for TunAddressPlan {
    fn default() -> Self {
        Self::parse("172.19.0.0/30", "fdfe:dcba:9876::/126").expect("valid default plan")
    }
}

impl TunAddressPlan {
    pub fn parse(v4_str: &str, v6_str: &str) -> Result<Self> {
        let v4: Ipv4Net = v4_str.trim().parse().context("invalid IPv4 subnet")?;
        ensure!(
            v4.network() == v4.addr(),
            "TUN IPv4 subnet must be network-aligned"
        );
        ensure!(v4.prefix_len() <= 30, "TUN IPv4 prefix must be <= 30");
        let start = u32::from(v4.network());
        let end = u32::from(v4.broadcast());
        let is_private = [
            (0x0a00_0000, 0x0aff_ffff),
            (0xac10_0000, 0xac1f_ffff),
            (0xc0a8_0000, 0xc0a8_ffff),
        ]
        .into_iter()
        .any(|(first, last)| start >= first && end <= last);
        ensure!(is_private, "TUN IPv4 subnet must be RFC1918 private space");

        let v6: Ipv6Net = v6_str.trim().parse().context("invalid IPv6 subnet")?;
        ensure!(
            v6.network() == v6.addr(),
            "TUN IPv6 subnet must be network-aligned"
        );
        ensure!(
            (7..=126).contains(&v6.prefix_len()),
            "TUN IPv6 prefix must be 7..=126"
        );
        let first_byte = v6.network().octets()[0];
        ensure!(
            (first_byte & 0xfe) == 0xfc,
            "TUN IPv6 subnet must be ULA (fc00::/7)"
        );

        let ipv4_address = Ipv4Addr::from(start + 1);
        let ipv4_dns = Ipv4Addr::from(start + 2);
        let ipv6_address = Ipv6Addr::from(u128::from(v6.network()) + 1);

        Ok(Self {
            ipv4_subnet: v4,
            ipv6_subnet: v6,
            ipv4_address,
            ipv4_dns,
            ipv6_address,
        })
    }

    pub fn ipv4_cidr(&self) -> String {
        format!("{}/{}", self.ipv4_address, self.ipv4_subnet.prefix_len())
    }

    pub fn ipv6_cidr(&self) -> String {
        format!("{}/{}", self.ipv6_address, self.ipv6_subnet.prefix_len())
    }

    pub fn inet4_net(&self) -> Ipv4Net {
        Ipv4Net::new(self.ipv4_address, self.ipv4_subnet.prefix_len()).expect("valid inet4")
    }

    pub fn inet6_net(&self) -> Ipv6Net {
        Ipv6Net::new(self.ipv6_address, self.ipv6_subnet.prefix_len()).expect("valid inet6")
    }
}

// -----------------------------------------------------------------------------
// Offline GeoIP lookup & fallback Country verification
// -----------------------------------------------------------------------------

struct MmapDb {
    path: PathBuf,
    stamp: (u64, u64, i64, i64),
    reader: Reader<Mmap>,
}

static COUNTRY_DB_SLOT: Mutex<Option<MmapDb>> = Mutex::new(None);
static ASN_DB_SLOT: Mutex<Option<MmapDb>> = Mutex::new(None);

fn file_stamp(meta: &Metadata) -> (u64, u64, i64, i64) {
    (meta.ino(), meta.len(), meta.mtime(), meta.mtime_nsec())
}

fn with_db<T>(
    slot: &Mutex<Option<MmapDb>>,
    path: &Path,
    f: impl FnOnce(&Reader<Mmap>) -> Option<T>,
) -> Option<T> {
    let stamp = file_stamp(&std::fs::metadata(path).ok()?);
    let mut slot = slot.lock();
    let fresh = slot
        .as_ref()
        .is_some_and(|db| db.path == path && db.stamp == stamp);
    if !fresh {
        *slot = None;
        // SAFETY: GeoX files are replaced atomically via write-then-rename.
        let reader = unsafe { Reader::open_mmap(path) }.ok()?;
        *slot = Some(MmapDb {
            path: path.to_owned(),
            stamp,
            reader,
        });
    }
    f(&slot.as_ref()?.reader)
}

pub fn lookup_ip_geo(home_dir: &Path, ip_str: &str) -> IpGeoDto {
    let Ok(ip) = ip_str.trim().parse::<IpAddr>() else {
        return IpGeoDto::default();
    };
    let ip = ip.to_canonical();
    let country = with_db(&COUNTRY_DB_SLOT, &home_dir.join(COUNTRY_DB), |reader| {
        let found = reader.lookup(ip).ok()?;
        ["country", "registered_country"].iter().find_map(|key| {
            let code = found
                .decode_path::<&str>(&[PathElement::Key(key), PathElement::Key("iso_code")])
                .ok()??;
            (!code.is_empty()).then(|| code.to_owned())
        })
    });
    let (asn, org) = with_db(&ASN_DB_SLOT, &home_dir.join(ASN_DB), |reader| {
        let found = reader.lookup(ip).ok()?;
        let number = found
            .decode_path::<u32>(&[PathElement::Key("autonomous_system_number")])
            .ok()
            .flatten();
        let org = found
            .decode_path::<&str>(&[PathElement::Key("autonomous_system_organization")])
            .ok()
            .flatten()
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        Some((number, org))
    })
    .unwrap_or_default();
    IpGeoDto { country, asn, org }
}

pub fn check_fallback_geoip(home_dir: &Path) -> bool {
    let path = home_dir.join(COUNTRY_DB);
    let mut opts = std::fs::OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let Ok(file) = opts.open(path) else {
        return false;
    };
    let Ok(meta) = file.metadata() else {
        return false;
    };
    if !meta.is_file()
        || !(1..=meowz_config::PreparedFallbackGeoIp::MAX_BYTES as u64).contains(&meta.len())
    {
        return false;
    }
    let mut bytes = Vec::new();
    if file
        .take(meowz_config::PreparedFallbackGeoIp::MAX_BYTES as u64 + 1)
        .read_to_end(&mut bytes)
        .is_err()
    {
        return false;
    }
    if bytes.len() as u64 != meta.len() {
        return false;
    }
    meowz_config::PreparedFallbackGeoIp::from_bytes(bytes).is_ok()
}

pub fn load_prepared_fallback_geoip(
    home_dir: &Path,
) -> Result<meowz_config::PreparedFallbackGeoIp> {
    let path = home_dir.join(COUNTRY_DB);
    let mut opts = std::fs::OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = opts.open(path).context("open Country.mmdb")?;
    let meta = file.metadata()?;
    ensure!(
        meta.is_file()
            && (1..=meowz_config::PreparedFallbackGeoIp::MAX_BYTES as u64).contains(&meta.len()),
        "invalid Country.mmdb"
    );
    let mut bytes = Vec::new();
    file.take(meowz_config::PreparedFallbackGeoIp::MAX_BYTES as u64 + 1)
        .read_to_end(&mut bytes)?;
    ensure!(
        bytes.len() as u64 == meta.len(),
        "Country.mmdb changed while reading"
    );
    meowz_config::PreparedFallbackGeoIp::from_bytes(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn override_codec_and_section_locking_roundtrip() {
        let base = ConfigurationOverride::decode(
            r#"{"version":1,"ipv6":"FORCE_ON","appQuic":"BLOCK_UDP_443","coreBehavior":{"unifiedDelay":true,"findProcessMode":"OFF"},"dnsHijacking":false}"#,
        )
        .unwrap();
        assert_eq!(base.ipv6, Ipv6Override::ForceOn);
        assert!(base.blocks_app_udp_443());
        assert!(!base.intercepts_plain_dns());

        let encoded = base.encode().unwrap();
        let decoded = ConfigurationOverride::decode(&encoded).unwrap();
        assert_eq!(decoded, base);

        let mut changed = base.clone();
        changed.dns_ipv6 = Some(true);
        assert!(OverrideSection::Main.matches(&base, &changed));
        assert!(!OverrideSection::DnsIpv6.matches(&base, &changed));
        let merged = OverrideSection::DnsIpv6.patch(&base, &changed);
        assert_eq!(merged.dns_ipv6, Some(true));
        assert_eq!(merged.ipv6, Ipv6Override::ForceOn);
    }

    #[test]
    fn yaml_merges_and_policy_order_are_preserved() {
        let yaml = r#"
x-common: &common
  log-level: debug
  unified-delay: true
<<: *common
mixed-port: 7890
external-controller: 127.0.0.1:9090
ipv6: true
dns:
  enable: true
  nameserver-policy:
    "z.example": 1.1.1.1
    "a.example": 8.8.8.8
proxies:
  - name: direct-node
    type: direct
"#;
        let preview = preview_profile_overrides(yaml).unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&preview).unwrap();
        assert_eq!(parsed["ipv6"], true);
        assert_eq!(parsed["unifiedDelay"], true);
        assert_eq!(parsed["logLevel"], "debug");
        assert_eq!(parsed["findProcessMode"], "always");

        let stripped = strip_profile_map(yaml).unwrap();
        assert!(!stripped.contains_key("mixed-port"));
        assert!(!stripped.contains_key("external-controller"));
        let policy_keys: Vec<&str> = stripped["dns"].as_map().unwrap()["nameserver-policy"]
            .as_map()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(policy_keys, vec!["z.example", "a.example"]);
    }

    #[test]
    fn tun_address_plan_validates_private_and_ula_ranges() {
        let plan = TunAddressPlan::parse("10.90.0.0/24", "fd7b::/126").unwrap();
        assert_eq!(plan.ipv4_cidr(), "10.90.0.1/24");
        assert_eq!(plan.ipv4_dns, Ipv4Addr::new(10, 90, 0, 2));
        assert_eq!(plan.ipv6_cidr(), "fd7b::1/126");

        assert!(TunAddressPlan::parse("10.90.0.1/24", "fd7b::/126").is_err());
        assert!(TunAddressPlan::parse("8.8.8.0/24", "fd7b::/126").is_err());
        assert!(TunAddressPlan::parse("10.90.0.0/24", "2001:db8::/126").is_err());
    }

    #[test]
    fn engine_dns_block_preserves_builtin_and_custom_semantics() {
        let block = engine_dns_block(
            None,
            &DnsUpstreams::Cn,
            &NameserverPolicyOverride::default(),
        )
        .unwrap();
        assert_eq!(block["enhanced-mode"].as_str(), Some("fake-ip"));
        assert_eq!(block["fake-ip-range"].as_str(), Some("28.0.0.0/8"));
        assert_eq!(
            block["nameserver"].as_seq().unwrap()[0].as_str(),
            Some("tcp://119.29.29.29")
        );

        let (custom, owner) = DnsUpstreams::decode_scoped(
            r#"{"version":1,"mode":"custom","upstreams":[{"transport":"https","endpoint":"1.1.1.1/dns-query","egress":"direct"}]}"#,
        )
        .unwrap();
        assert_eq!(owner, None);
        let custom_block =
            engine_dns_block(None, &custom, &NameserverPolicyOverride::default()).unwrap();
        assert_eq!(
            custom_block["nameserver"].as_seq().unwrap()[0].as_str(),
            Some("https://1.1.1.1/dns-query?h3=false")
        );
    }
}
