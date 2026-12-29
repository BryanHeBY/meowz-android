//! Wire protocol DTOs matching `docs/KSU_PROTOCOL.md` and `ksu-client` Kotlin models.

use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 1;
pub const DAEMON_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const ENGINE_VERSION: &str = env!("MEOWZ_ENGINE_VERSION");

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuErrorBody {
    pub error: String,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub code: Option<String>,
}

impl KsuErrorBody {
    pub fn new(error: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            error: error.into(),
            message: message.into(),
            code: None,
        }
    }

    pub fn with_code(
        error: impl Into<String>,
        message: impl Into<String>,
        code: impl Into<String>,
    ) -> Self {
        Self {
            error: error.into(),
            message: message.into(),
            code: Some(code.into()),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuOkResponse {
    pub ok: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuPingResponse {
    pub ok: bool,
    pub pid: i32,
    pub daemon_version: String,
    pub engine_version: String,
    pub protocol_version: u32,
    pub allow_app_manage: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum KsuProxyMode {
    #[default]
    #[serde(rename = "tproxy")]
    Tproxy,
    #[serde(rename = "tun")]
    Tun,
    #[serde(rename = "system_proxy")]
    SystemProxy,
}

impl KsuProxyMode {
    pub fn as_wire(self) -> &'static str {
        match self {
            Self::Tproxy => "tproxy",
            Self::Tun => "tun",
            Self::SystemProxy => "system_proxy",
        }
    }

    pub fn parse_wire(s: &str) -> Option<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "tproxy" => Some(Self::Tproxy),
            "tun" => Some(Self::Tun),
            "system_proxy" | "system-proxy" => Some(Self::SystemProxy),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum KsuServiceState {
    #[default]
    Stopped,
    Idle,
    Connecting,
    Connected,
    Stopping,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuActualPortsDto {
    pub mixed_port: u16,
    pub tproxy_port: u16,
}

impl Default for KsuActualPortsDto {
    fn default() -> Self {
        Self {
            mixed_port: 0,
            tproxy_port: 7893,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuTunAddressesDto {
    pub ipv4_cidr: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ipv6_cidr: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuRuntimeDto {
    #[serde(default)]
    pub lan_interfaces: Vec<LanStatus>,
    pub state: KsuServiceState,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub profile_id: Option<i64>,
    pub profile_name: String,
    pub desired_mode: KsuProxyMode,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub actual_mode: Option<KsuProxyMode>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub actual_firewall_v4: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub actual_firewall_v6: Option<String>,
    pub actual_ports: KsuActualPortsDto,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mixed_listener: Option<serde_json::Value>,
    pub system_proxy_applied: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pending_cleanup: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tun_addresses: Option<KsuTunAddressesDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_error_code: Option<String>,
    #[serde(default)]
    pub startup_phase: String,
    #[serde(default)]
    pub retry_attempt: u32,
    #[serde(default)]
    pub retry_in_seconds: u32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuCapabilitiesDto {
    pub tproxy_v4: bool,
    pub tproxy_v6: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub firewall_v4_backend: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub firewall_v6_backend: Option<String>,
    pub tun_supported: bool,
    pub diagnostics: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuPerAppDto {
    pub mode: String,
    pub packages: Vec<String>,
}

impl Default for KsuPerAppDto {
    fn default() -> Self {
        Self {
            mode: "proxy".into(),
            packages: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuTunPlanDto {
    pub ipv4_subnet: String,
    pub ipv6_subnet: String,
}

impl Default for KsuTunPlanDto {
    fn default() -> Self {
        Self {
            ipv4_subnet: "172.19.0.0/30".into(),
            ipv6_subnet: "fdfe:dcba:9876::/126".into(),
        }
    }
}

/// A selection survives disconnects. Addresses and indices come exclusively
/// from kernel observations and cannot be provided by an RPC client.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LanSelection {
    pub name: String,
    #[serde(default)]
    pub sources: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LanStatus {
    pub name: String,
    pub kind: String,
    pub index: u32,
    pub addresses: Vec<String>,
    pub listening: Vec<String>,
    pub forwarding: bool,
    pub explicit_error: String,
    pub forward_error: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuSettingsDto {
    #[serde(default)]
    pub mode: KsuProxyMode,
    #[serde(default)]
    pub system_proxy_auto_set: bool,
    #[serde(default = "default_mixed_port")]
    pub mixed_port: u16,
    #[serde(default)]
    pub inherit_mixed_port: bool,
    #[serde(default = "default_tproxy_port")]
    pub tproxy_port: u16,
    #[serde(default)]
    pub allow_lan: bool,
    #[serde(default)]
    pub forward_interfaces: Vec<LanSelection>,
    #[serde(default)]
    pub forward_enabled: bool,
    #[serde(default)]
    pub lan_interfaces: Vec<LanSelection>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub route_mode: Option<String>,
    #[serde(default)]
    pub per_app: KsuPerAppDto,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tun_address_plan: Option<KsuTunPlanDto>,
    #[serde(default)]
    pub start_on_boot: bool,
}

const fn default_mixed_port() -> u16 {
    crate::config_patch::mixed_policy::DEFAULT_MIXED_PORT
}

const fn default_tproxy_port() -> u16 {
    7893
}

impl Default for KsuSettingsDto {
    fn default() -> Self {
        Self {
            mode: KsuProxyMode::Tproxy,
            system_proxy_auto_set: false,
            mixed_port: default_mixed_port(),
            inherit_mixed_port: true,
            tproxy_port: default_tproxy_port(),
            allow_lan: false,
            forward_interfaces: Default::default(),
            forward_enabled: Default::default(),
            lan_interfaces: Default::default(),
            route_mode: None,
            per_app: KsuPerAppDto::default(),
            tun_address_plan: Some(KsuTunPlanDto::default()),
            start_on_boot: false,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuSettingsPatch {
    pub expected_revision: Option<u64>,
    pub mode: Option<String>,
    pub system_proxy_auto_set: Option<bool>,
    pub mixed_port: Option<i32>,
    pub tproxy_port: Option<i32>,
    pub allow_lan: Option<bool>,
    pub explicit_enabled: Option<bool>,
    pub forward_interfaces: Option<Vec<LanSelection>>,
    pub forward_enabled: Option<bool>,
    pub lan_interfaces: Option<Vec<LanSelection>>,
    pub route_mode: Option<String>,
    pub clear_route_mode: Option<bool>,
    /// Next start only. The empty string removes the stored override.
    pub next_route_mode: Option<String>,
    pub per_app: Option<KsuPerAppDto>,
    pub tun_address_plan: Option<KsuTunPlanDto>,
    pub start_on_boot: Option<bool>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuTrafficSummaryDto {
    pub tx_rate: u64,
    pub rx_rate: u64,
    pub tx_total: u64,
    pub rx_total: u64,
}

/// Exact match with Kotlin `ByteTotals(upload, download)`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ByteTotalsDto {
    pub upload: u64,
    pub download: u64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuSessionStatsDto {
    pub started_at: i64,
    pub wifi_ethernet: ByteTotalsDto,
    pub cellular: ByteTotalsDto,
    pub other: ByteTotalsDto,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuStatusResponse {
    pub daemon_version: String,
    pub engine_version: String,
    pub pid: Option<i32>,
    pub allow_app_manage: bool,
    pub revision: u64,
    pub runtime: KsuRuntimeDto,
    pub capabilities: KsuCapabilitiesDto,
    pub settings: KsuSettingsDto,
    pub traffic: KsuTrafficSummaryDto,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub session_stats: Option<KsuSessionStatsDto>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selected_profile_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub apply_error: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuStartRuntimeRequest {
    pub profile_id: Option<i64>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuSubscriptionUserInfoDto {
    pub upload: u64,
    pub download: u64,
    pub total: u64,
    pub expire: u64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuProfileDto {
    pub id: i64,
    pub name: String,
    pub url: String,
    pub yaml_content: String,
    pub selected: bool,
    pub last_updated: i64,
    pub tx: u64,
    pub rx: u64,
    pub selected_proxy: String,
    pub yaml_backup: String,
    pub user_info: KsuSubscriptionUserInfoDto,
    pub auto_update: bool,
    pub update_interval_hours: u32,
    pub applied_yaml: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuProfilesResponse {
    pub profiles: Vec<KsuProfileDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuAddSubscriptionRequest {
    pub name: String,
    pub url: String,
    #[serde(default = "default_true")]
    pub auto_update: bool,
    #[serde(default = "default_interval_hours")]
    pub update_interval_hours: u32,
}

const fn default_true() -> bool {
    true
}

const fn default_interval_hours() -> u32 {
    24
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuAddLocalRequest {
    pub name: String,
    pub yaml_content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuUpdateProfileRequest {
    pub name: String,
    pub url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuAutoUpdateRequest {
    pub enabled: bool,
    pub interval_hours: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDuplicateRequest {
    pub name: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuRefreshRequest {
    #[serde(default)]
    pub only_if_unedited: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuRefreshResponse {
    pub outcome: String,
    pub result: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub profile: Option<KsuProfileDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuUpdateYamlRequest {
    pub yaml_content: String,
    #[serde(flatten)]
    pub expected: KsuExpectedProfile,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuExpectedProfile {
    pub expected_yaml: Option<String>,
    pub expected_url: Option<String>,
    pub expected_last_updated: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuSelectedProxyRequest {
    pub proxy_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuValidateConfigRequest {
    pub yaml: String,
    #[serde(default)]
    pub dns_settings_json: String,
    #[serde(default)]
    pub dns_wire_override_json: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuYamlRequest {
    pub yaml: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuValidationResponse {
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuJsonPayloadResponse {
    pub json: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuOverrideSectionRequest {
    pub section: String,
    pub expected_json: String,
    pub candidate_json: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDnsSavedResponse {
    pub settings_json: String,
    pub invalid: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDnsApplyRequest {
    pub settings_json: String,
    pub selected_profile_id: i64,
    #[serde(default)]
    pub expected_run_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDnsApplyResponse {
    pub issue: Option<String>,
    pub outcome: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDnsStatusResponse {
    pub status_json: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuFallbackGeoIpResponse {
    pub available: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IpGeoDto {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub country: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub asn: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub org: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuProbeRequest {
    pub id: i64,
    #[serde(default)]
    pub proxy: String,
    pub kind: String,
    #[serde(default)]
    pub arg: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDailyTotalsDto {
    pub tx: u64,
    pub rx: u64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDailyTrafficResponse {
    pub today: KsuDailyTotalsDto,
    pub this_month: KsuDailyTotalsDto,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuFaultEventDto {
    pub time: i64,
    pub process: String,
    pub kind: String,
    #[serde(default)]
    pub code: i32,
    #[serde(default)]
    pub pid: i32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KsuDiagnosticsResponse {
    pub events: Vec<KsuFaultEventDto>,
}
