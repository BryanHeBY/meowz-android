//! Engine lifecycle manager coordinating MeowZ core, mode-specific data
//! planes (`tproxy` / `tun` / `system_proxy`), dynamic `trusted_local_router()`
//! mounting, live DNS updates, bounded probes, and subscription auto-updates.

use std::collections::hash_map::Entry;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::AtomicU32;
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{anyhow, Context, Result};
use dashmap::DashMap;
use meowz_api::embedded_runtime::{
    commit_dns_candidate, dns_state_summary, prepare_dns_candidate, DnsCommitContext,
    DnsPrepareParams, DnsRuntimeError,
};
use meowz_api::probe::{run_probe as core_run_probe, ProbeError, ProbeKind, ProbeRequest};
use meowz_api::ApiServer;
use meowz_common::{HostResolverLease, TunnelMode};
use meowz_config::proxy_provider::ProxyProvider;
use meowz_config::proxy_provider_refresh::ProxyProviderRefreshSupervisor;
use meowz_config::raw::RawConfig;
use meowz_config::rule_provider::RuleProvider;
use meowz_config::rule_provider_refresh::RefreshSupervisor;
use meowz_listener::mixed::{MixedListener, MixedStatus};
use meowz_listener::sniffer::SnifferRuntime;
use meowz_listener::tproxy::{
    bind_tcp_with_options, TProxyListener, TproxyFirewall, UidFilter, BLOCK_UDP_443, DNS_HIJACK,
};
use meowz_listener::tun::embedded::{self as tun_embedded, Forwarding as TunForwarding};
use meowz_listener::tun::{TunListenerConfig, TunRouteScope, TunStack};
use meowz_tunnel::Tunnel;
use parking_lot::{Mutex, RwLock};
use serde_json::{json, Value};
use tokio::sync::broadcast;
use tokio::task::JoinSet;
use tokio_util::sync::CancellationToken;
use tracing::{error, info, warn};
use uuid::Uuid;

use crate::android_net::{
    backend_name, build_per_app_policy, build_tproxy_firewall_plan, detect_active_network,
    detect_local_time_zone, firewall_pref_from_str, mixed_bind_addr, preflight_check_ports,
    probe_capabilities, ActiveNetworkKind, AndroidMarkProtector, AndroidOwnerLookup,
    BypassSnapshot, KernelTunDevice, KernelTunGuard, PackageUidCache, PortConflictError,
    SystemProxyGuard,
};
use crate::config_patch::{
    check_fallback_geoip, load_prepared_fallback_geoip, prepare_runtime_yaml, DnsIssue,
    DnsUpstreams, TunAddressPlan,
};
use crate::protocol::{
    ByteTotalsDto, KsuActualPortsDto, KsuCapabilitiesDto, KsuDnsApplyResponse, KsuPerAppDto,
    KsuProbeRequest, KsuProxyMode, KsuRuntimeDto, KsuServiceState, KsuSessionStatsDto,
    KsuSettingsDto, KsuSettingsPatch, KsuStatusResponse, KsuSubscriptionUserInfoDto,
    KsuTrafficSummaryDto, KsuTunAddressesDto, DAEMON_VERSION, ENGINE_VERSION,
};
use crate::protocol::{KsuExpectedProfile, KsuProfileDto, KsuRefreshResponse};
use crate::storage::{now_millis, DaemonConfig, Store, StoreError};

mod networks;
mod startup;
use startup::public_start_error;
pub(crate) use startup::StartIssue;

/// Transparent Android traffic often uses the shared system resolver.
/// Supply a bounded, non-overriding sniff default only when the profile has
/// not expressed its own sniffer preference (including the legacy alias).
fn tproxy_sniffer_config(
    raw: &RawConfig,
    mut config: meowz_common::sniffer::SnifferConfig,
) -> meowz_common::sniffer::SnifferConfig {
    if raw.sniffer.is_none() && raw.tproxy_sni.is_none() {
        config.enable = true;
        config.quic_ports = vec![443];
    }
    config
}

const PROVIDER_STARTUP_WINDOW: Duration = Duration::from_secs(3);

#[derive(Clone)]
struct RuntimeSnapshot {
    startup: startup::Progress,
    state: KsuServiceState,
    run_id: Option<String>,
    profile_id: Option<i64>,
    profile_name: String,
    desired_mode: KsuProxyMode,
    actual_mode: Option<KsuProxyMode>,
    actual_firewall_v4: Option<String>,
    actual_firewall_v6: Option<String>,
    actual_ports: KsuActualPortsDto,
    mixed: Arc<RwLock<MixedStatus>>,
    system_proxy_applied: bool,
    tun_addresses: Option<KsuTunAddressesDto>,
    last_error: Option<String>,
    last_error_code: Option<String>,
    started_at: i64,
    traffic: KsuTrafficSummaryDto,
    session_stats: Option<KsuSessionStatsDto>,
}

impl RuntimeSnapshot {
    fn from_settings(settings: &KsuSettingsDto) -> Self {
        Self {
            startup: Default::default(),
            state: KsuServiceState::Stopped,
            run_id: None,
            profile_id: None,
            profile_name: String::new(),
            desired_mode: settings.mode,
            actual_mode: None,
            actual_firewall_v4: None,
            actual_firewall_v6: None,
            actual_ports: KsuActualPortsDto {
                mixed_port: settings.mixed_port,
                tproxy_port: settings.tproxy_port,
            },
            mixed: Arc::new(RwLock::new(MixedStatus::Inactive)),
            system_proxy_applied: false,
            tun_addresses: None,
            last_error: None,
            last_error_code: None,
            started_at: 0,
            traffic: KsuTrafficSummaryDto::default(),
            session_stats: None,
        }
    }

    /// The snapshot describes the *outcome of recovery*. The caller still needs
    /// the typed bind error to return 409, even if recovery succeeded. Only the
    /// conflict metadata is safe to carry out of either startup attempt.
    fn replacement_failure(
        &mut self,
        candidate: anyhow::Error,
        restore_failure: Option<anyhow::Error>,
    ) -> anyhow::Error {
        let (message, code) = if restore_failure.is_none() {
            (
                "Candidate failed, previous profile restarted",
                "profile_restored",
            )
        } else {
            (
                "Candidate failed, previous profile could not restart",
                "profile_restore_failed",
            )
        };
        self.last_error = Some(message.into());
        self.last_error_code = Some(code.into());
        let conflict = candidate.downcast_ref::<PortConflictError>().or_else(|| {
            restore_failure
                .as_ref()?
                .downcast_ref::<PortConflictError>()
        });
        match conflict {
            Some(conflict) => anyhow::Error::new(conflict.clone()),
            None => anyhow!(message),
        }
    }

    fn to_dto(&self) -> KsuRuntimeDto {
        let mixed = *self.mixed.read();
        let mut ports = self.actual_ports.clone();
        ports.mixed_port = mixed.bound_address().map_or(0, |address| address.port());
        KsuRuntimeDto {
            lan_interfaces: Vec::new(),
            startup_phase: self.startup.phase.into(),
            retry_attempt: self.startup.attempt,
            retry_in_seconds: self.startup.delay,
            state: self.state,
            run_id: self.run_id.clone(),
            profile_id: self.profile_id,
            profile_name: self.profile_name.clone(),
            desired_mode: self.desired_mode,
            actual_mode: self.actual_mode,
            actual_firewall_v4: self.actual_firewall_v4.clone(),
            actual_firewall_v6: self.actual_firewall_v6.clone(),
            actual_ports: ports,
            mixed_listener: Some(mixed.to_json()),
            system_proxy_applied: self.system_proxy_applied,
            pending_cleanup: Vec::new(),
            tun_addresses: self.tun_addresses.clone(),
            last_error: self.last_error.clone(),
            last_error_code: self.last_error_code.clone(),
        }
    }
}

enum ProbeSlot {
    Cancelled(Instant),
    Running(CancellationToken),
}

#[derive(Debug, Default)]
pub(crate) struct TrafficAccountant {
    daily_tx: u64,
    daily_rx: u64,
    profile_tx: u64,
    profile_rx: u64,
}

impl TrafficAccountant {
    fn retire(
        &self,
        store: &Store,
        run_id: &str,
        total_tx: u64,
        total_rx: u64,
        tz: meowz_common::traffic_ledger::TimeZone,
    ) -> Result<()> {
        store.defer_final_daily_delta(
            run_id,
            total_tx.saturating_sub(self.daily_tx),
            total_rx.saturating_sub(self.daily_rx),
            crate::storage::now_unix_secs(),
            tz,
        )
    }
}

#[derive(Debug, Default)]
pub(crate) struct SessionNetworkMeter {
    wifi_ethernet: ByteTotalsDto,
    cellular: ByteTotalsDto,
    other: ByteTotalsDto,
    last_tx: u64,
    last_rx: u64,
    current: ActiveNetworkKind,
}

impl SessionNetworkMeter {
    pub(crate) fn new(initial: ActiveNetworkKind) -> Self {
        Self {
            current: initial,
            ..Self::default()
        }
    }

    pub(crate) fn charge(&mut self, total_tx: u64, total_rx: u64) {
        let dtx = total_tx.saturating_sub(self.last_tx);
        let drx = total_rx.saturating_sub(self.last_rx);
        self.last_tx = total_tx;
        self.last_rx = total_rx;
        let bucket = match self.current {
            ActiveNetworkKind::Wifi | ActiveNetworkKind::Ethernet => &mut self.wifi_ethernet,
            ActiveNetworkKind::Cellular => &mut self.cellular,
            ActiveNetworkKind::Other => &mut self.other,
        };
        bucket.upload = bucket.upload.saturating_add(dtx);
        bucket.download = bucket.download.saturating_add(drx);
    }

    pub(crate) fn set_network(&mut self, next: ActiveNetworkKind) -> bool {
        if self.current == next {
            return false;
        }
        self.current = next;
        true
    }

    pub(crate) fn snapshot(&self, started_at: i64) -> KsuSessionStatsDto {
        KsuSessionStatsDto {
            started_at,
            wifi_ethernet: self.wifi_ethernet.clone(),
            cellular: self.cellular.clone(),
            other: self.other.clone(),
        }
    }
}

#[cfg(test)]
pub(crate) fn flush_traffic_accounting(
    store: &Store,
    profile_id: i64,
    accountant: &Mutex<TrafficAccountant>,
    total_tx: u64,
    total_rx: u64,
) {
    flush_traffic_accounting_with_tz(
        store,
        profile_id,
        accountant,
        total_tx,
        total_rx,
        detect_local_time_zone(),
    );
}

pub(crate) fn flush_traffic_accounting_with_tz(
    store: &Store,
    profile_id: i64,
    accountant: &Mutex<TrafficAccountant>,
    total_tx: u64,
    total_rx: u64,
    tz: meowz_common::traffic_ledger::TimeZone,
) {
    let mut cursor = accountant.lock();
    let daily_dtx = total_tx.saturating_sub(cursor.daily_tx);
    let daily_drx = total_rx.saturating_sub(cursor.daily_rx);
    if daily_dtx > 0 || daily_drx > 0 {
        match store.add_daily_traffic_at(daily_dtx, daily_drx, crate::storage::now_unix_secs(), tz)
        {
            Ok(()) => {
                cursor.daily_tx = total_tx;
                cursor.daily_rx = total_rx;
            }
            Err(err) => warn!("failed flushing daily traffic delta: {err:#}"),
        }
    }
    let prof_dtx = total_tx.saturating_sub(cursor.profile_tx);
    let prof_drx = total_rx.saturating_sub(cursor.profile_rx);
    if prof_dtx > 0 || prof_drx > 0 {
        match store.add_profile_traffic(profile_id, prof_dtx, prof_drx) {
            Ok(()) => {
                cursor.profile_tx = total_tx;
                cursor.profile_rx = total_rx;
            }
            Err(err) => warn!("failed flushing profile {profile_id} traffic delta: {err:#}"),
        }
    }
}

pub(crate) async fn wait_tun_ready(
    ready_rx: tokio::sync::oneshot::Receiver<()>,
    timeout: Duration,
) -> Result<()> {
    match tokio::time::timeout(timeout, ready_rx).await {
        Ok(Ok(())) => Ok(()),
        Ok(Err(_)) => Err(anyhow!("Kernel TUN worker exited before signaling ready")),
        Err(_) => Err(anyhow!(
            "Kernel TUN worker timed out waiting for ready signal after {}s",
            timeout.as_secs()
        )),
    }
}

#[derive(PartialEq, Eq)]
struct InstalledApps {
    policy: KsuPerAppDto,
    filter: UidFilter,
}

impl InstalledApps {
    fn apply(
        &mut self,
        desired: &KsuPerAppDto,
        filter: UidFilter,
        update: impl FnOnce(&UidFilter) -> std::io::Result<()>,
    ) -> std::io::Result<()> {
        // Advance only after both families accepted this precise UID set.
        update(&filter)?;
        self.filter = filter;
        self.policy = desired.clone();
        Ok(())
    }

    fn is_current(&self, packages: &PackageUidCache) -> bool {
        build_per_app_policy(&self.policy, packages).is_ok_and(|(filter, _)| filter == self.filter)
    }
}

fn selected_tun_plan(settings: &KsuSettingsDto) -> Result<TunAddressPlan> {
    settings
        .tun_address_plan
        .as_ref()
        .map(|p| TunAddressPlan::parse(&p.ipv4_subnet, &p.ipv6_subnet))
        .transpose()
        .context("Invalid stored TUN address plan")
        .map(Option::unwrap_or_default)
}

struct RunningHandle {
    lan: crate::lan::Runtime,
    profile: KsuProfileDto,
    clash_router: axum::Router,
    run_id: String,
    profile_id: i64,
    actual_mode: KsuProxyMode,
    configured_mixed_port: u16,
    effective_mixed_port: u16,
    use_v6: bool,
    tunnel: Tunnel,
    raw: Arc<RwLock<RawConfig>>,
    proxy_providers: Arc<DashMap<String, Arc<ProxyProvider>>>,
    rule_providers: Arc<RwLock<HashMap<String, Arc<RuleProvider>>>>,
    _proxy_refresh: Arc<ProxyProviderRefreshSupervisor>,
    _rule_refresh: Arc<RefreshSupervisor>,
    _resolver_lease: HostResolverLease,
    _forwarding_flags: Arc<AtomicU32>,
    effective_flags: crate::config_patch::EffectiveRuntimeFlags,
    fallback_geoip: Arc<Mutex<Option<meowz_config::PreparedFallbackGeoIp>>>,
    require_geoip: bool,
    dns_proxy_checks: meowz_config::DnsProxyChecks,
    dns_revision: Mutex<u64>,
    network_generation: u64,
    installed_apps: InstalledApps,
    bypass: BypassSnapshot,
    tproxy_port: u16,
    tproxy_firewall: Option<TproxyFirewall>,
    tun_guard: Option<KernelTunGuard>,
    tun_addresses: Option<KsuTunAddressesDto>,
    system_proxy_guard: Option<SystemProxyGuard>,
    api_shutdown: CancellationToken,
    stop_token: CancellationToken,
    tasks: JoinSet<()>,
    traffic_accountant: Arc<Mutex<TrafficAccountant>>,
    session_meter: Arc<Mutex<SessionNetworkMeter>>,
}

// A sample without its policy cannot attest that an edited source list
// or a withdrawal has taken effect. Keep them in one snapshot for /status.
#[derive(Default)]
struct LanReceipt {
    applied: KsuSettingsDto,
    rows: Vec<crate::protocol::LanStatus>,
}

impl LanReceipt {
    fn matches(&self, desired: &KsuSettingsDto) -> bool {
        let live = &self.applied;
        live.forward_enabled == desired.forward_enabled
            && live.allow_lan == desired.allow_lan
            && (!live.forward_enabled
                || (live.forward_interfaces == desired.forward_interfaces
                    && live.tproxy_port == desired.tproxy_port
                    && live.mode == desired.mode))
            && (!live.allow_lan
                || (live.lan_interfaces == desired.lan_interfaces
                    && live.mixed_port == desired.mixed_port))
    }
}

pub struct EngineManager {
    inventory: RwLock<Vec<crate::lan::discovery::Interface>>,
    lan_rows: RwLock<LanReceipt>,
    pub store: Arc<Store>,
    pub daemon_cfg: Arc<DaemonConfig>,
    pub packages: Arc<PackageUidCache>,
    pub active_clash_router: Arc<RwLock<Option<axum::Router>>>,
    lifecycle_lock: tokio::sync::Mutex<()>,
    resume: Mutex<Option<CancellationToken>>,
    tproxy_lease: crate::tproxy_lease::TproxyLease,
    runtime_state: Arc<RwLock<RuntimeSnapshot>>,
    running: Arc<tokio::sync::Mutex<Option<RunningHandle>>>,
    capabilities: Arc<RwLock<KsuCapabilitiesDto>>,
    probes: Arc<Mutex<HashMap<i64, ProbeSlot>>>,
}

// Drop the transport error entirely. Its source chain can contain the
// full URL, credentials, query parameters, or response body.
fn subscription_download_error(_: impl std::fmt::Display) -> anyhow::Error {
    anyhow!("Subscription download failed")
}

impl EngineManager {
    pub fn new(
        store: Arc<Store>,
        daemon_cfg: Arc<DaemonConfig>,
        packages: Arc<PackageUidCache>,
    ) -> Arc<Self> {
        let settings = store.load_settings().unwrap_or_default().settings;
        let (_, caps_dto) = probe_capabilities(&daemon_cfg);
        Arc::new(Self {
            store,
            daemon_cfg,
            packages,
            active_clash_router: Arc::new(RwLock::new(None)),
            lifecycle_lock: tokio::sync::Mutex::new(()),
            inventory: Default::default(),
            lan_rows: Default::default(),
            resume: Mutex::new(None),
            tproxy_lease: Default::default(),
            runtime_state: Arc::new(RwLock::new(RuntimeSnapshot::from_settings(&settings))),
            running: Arc::new(tokio::sync::Mutex::new(None)),
            capabilities: Arc::new(RwLock::new(caps_dto)),
            probes: Arc::new(Mutex::new(HashMap::new())),
        })
    }

    pub fn refresh_capabilities(&self) -> KsuCapabilitiesDto {
        let (_, caps_dto) = probe_capabilities(&self.daemon_cfg);
        *self.capabilities.write() = caps_dto.clone();
        caps_dto
    }

    pub fn status(&self) -> KsuStatusResponse {
        let stored = self.store.load_settings().unwrap_or_default();
        let snap = self.runtime_state.read().clone();
        let caps = self.capabilities.read().clone();
        let selected_profile_id = self
            .store
            .get_selected_profile()
            .ok()
            .flatten()
            .map(|p| p.id);
        let mut runtime = snap.to_dto();
        {
            let receipt = self.lan_rows.read();
            let live = runtime.state == KsuServiceState::Connected;
            let confirmed = receipt.matches(&stored.settings);
            if live && !confirmed {
                runtime.pending_cleanup.push("lan_update".into());
            }
            runtime.lan_interfaces = if live
                && confirmed
                && !receipt.rows.is_empty()
                && (stored.settings.allow_lan || stored.settings.forward_enabled)
            {
                receipt.rows.clone()
            } else {
                crate::lan::inactive(&self.inventory.read(), &stored.settings)
            };
        }
        if runtime.state == KsuServiceState::Stopped {
            runtime.run_id = None;
            runtime.profile_id = None;
            runtime.profile_name.clear();
            runtime.pending_cleanup = crate::android_net::pending_cleanup(self.store.data_dir());
            if self.tproxy_lease.pending() && !runtime.pending_cleanup.iter().any(|s| s == "tproxy")
            {
                runtime.pending_cleanup.push("tproxy".into());
            }
            if !runtime.pending_cleanup.is_empty() {
                let cause = runtime.last_error.unwrap_or_default();
                runtime.last_error = Some(format!(
                    "Stopped with cleanup pending for {:?}. {cause}",
                    runtime.pending_cleanup
                ));
                if runtime.startup_phase != "recovery_blocked" {
                    runtime.last_error_code = Some("cleanup_pending".into());
                }
            }
        }
        KsuStatusResponse {
            daemon_version: DAEMON_VERSION.into(),
            engine_version: ENGINE_VERSION.into(),
            pid: Some(std::process::id() as i32),
            allow_app_manage: self.daemon_cfg.allow_app_manage,
            revision: stored.revision,
            runtime,
            capabilities: caps,
            settings: stored.settings,
            traffic: snap.traffic,
            session_stats: snap.session_stats,
            selected_profile_id,
            apply_error: None,
        }
    }

    pub fn is_running(&self) -> bool {
        self.runtime_state.read().state == KsuServiceState::Connected
    }

    pub async fn running_profile_id(&self) -> Option<i64> {
        self.running.lock().await.as_ref().map(|h| h.profile_id)
    }

    pub async fn start(self: &Arc<Self>, profile_id: Option<i64>) -> Result<KsuStatusResponse> {
        self.start_requested(profile_id).await
    }

    pub fn cancel_startup(&self) {
        self.cancel_resume();
    }

    pub async fn stop(self: &Arc<Self>) -> KsuStatusResponse {
        self.cancel_resume();
        let _guard = self.lifecycle_lock.lock().await;
        self.cancel_resume();
        self.stop_locked().await
    }

    pub async fn restart(self: &Arc<Self>, profile_id: Option<i64>) -> Result<KsuStatusResponse> {
        let _guard = self.lifecycle_lock.lock().await;
        if self.running_profile_id().await.is_none() {
            // A restart during boot backoff must retain retry semantics and
            // the recovery gate until the previous state is actually retired.
            return self.start_or_retry_locked(profile_id).await;
        }
        self.cancel_resume();
        let profile = self.resolve_profile(profile_id)?;
        self.replace_running_locked(profile, false).await?;
        Ok(self.status())
    }

    pub async fn reload(self: &Arc<Self>) -> Result<KsuStatusResponse> {
        let _guard = self.lifecycle_lock.lock().await;
        if self.running_profile_id().await.is_some() {
            self.replace_running_locked(self.resolve_profile(None)?, false)
                .await?;
        }
        Ok(self.status())
    }

    fn resolve_profile(&self, id: Option<i64>) -> Result<KsuProfileDto, StoreError> {
        let profile = match id {
            Some(id) => self.store.get_profile(id)?,
            None => self.store.get_selected_profile()?,
        };
        profile.ok_or_else(|| StoreError::NotFound("Profile not found".into()))
    }

    pub async fn select_profile(
        self: &Arc<Self>,
        id: i64,
    ) -> Result<KsuStatusResponse, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        let profile = self.resolve_profile(Some(id))?;
        if self.running_profile_id().await.is_some() {
            self.replace_running_locked(profile, false).await?;
        } else {
            self.prevalidate_candidate(&profile).await?;
            self.store.select_profile(id)?;
        }
        Ok(self.status())
    }

    pub async fn edit_profile(
        self: &Arc<Self>,
        id: i64,
        yaml: Option<&str>,
        expected: &KsuExpectedProfile,
    ) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        let candidate = self.store.edited_candidate(id, yaml, expected)?;
        self.commit_edit_locked(candidate).await
    }

    pub async fn refresh_profile(
        self: &Arc<Self>,
        expected: &KsuProfileDto,
        yaml: &str,
        user_info: KsuSubscriptionUserInfoDto,
        only_if_unedited: bool,
    ) -> Result<KsuRefreshResponse, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        let (result, candidate) =
            self.store
                .prepare_refresh(expected, yaml, Some(user_info), only_if_unedited)?;
        if result != "Updated" {
            return Ok(KsuRefreshResponse {
                result,
                profile: candidate,
                outcome: "skipped".into(),
            });
        }
        let profile = self
            .commit_edit_locked(candidate.expect("Updated includes candidate"))
            .await?;
        let outcome = if self.running_profile_id().await == Some(profile.id) {
            "applied"
        } else {
            "saved"
        };
        Ok(KsuRefreshResponse {
            result,
            profile: Some(profile),
            outcome: outcome.into(),
        })
    }

    async fn commit_edit_locked(
        self: &Arc<Self>,
        candidate: KsuProfileDto,
    ) -> Result<KsuProfileDto, StoreError> {
        if self.running_profile_id().await == Some(candidate.id) {
            self.replace_running_locked(candidate, true)
                .await
                .map_err(StoreError::from)
        } else {
            self.prevalidate_candidate(&candidate).await?;
            self.store.publish_profile(&candidate, false, true)
        }
    }

    pub async fn delete_profile(self: &Arc<Self>, id: i64) -> Result<(), StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        if self.running_profile_id().await == Some(id) {
            self.stop_locked().await;
        }
        self.store.delete_profile(id)
    }

    /// Serialize metadata edits with activation. A late subscription download
    /// is compared again inside this same critical section before publishing.
    pub async fn update_profile_meta(
        &self,
        id: i64,
        name: String,
        url: String,
    ) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        self.store.update_profile_meta(id, name, url)
    }

    pub async fn save_override_section(
        &self,
        id: Option<i64>,
        section: crate::config_patch::OverrideSection,
        expected: &str,
        candidate: &str,
    ) -> Result<String, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        self.store
            .save_override_section(id, section, expected, candidate)
    }

    pub async fn set_auto_update(
        &self,
        id: i64,
        enabled: bool,
        interval: u32,
    ) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        self.store.set_profile_auto_update(id, enabled, interval)
    }

    async fn prevalidate_candidate(&self, profile: &KsuProfileDto) -> Result<()> {
        let stored = self.store.load_settings()?;
        build_per_app_policy(&stored.settings.per_app, &self.packages)?;
        let global_ov = self.store.load_override(None)?;
        let profile_ov = self.store.load_override(Some(profile.id))?;
        let effective_ov = profile_ov.with_inherited(&global_ov);
        let dns_saved = self.store.load_dns()?;
        let (dns_mode, dns_owner) =
            if dns_saved.invalid || dns_saved.settings_json.trim().is_empty() {
                (DnsUpstreams::Inherit, None)
            } else {
                DnsUpstreams::decode_scoped(&dns_saved.settings_json)
                    .unwrap_or((DnsUpstreams::Inherit, None))
            };
        let effective_dns_mode = if dns_mode.require_scope(dns_owner, profile.id).is_ok() {
            dns_mode
        } else {
            DnsUpstreams::Inherit
        };
        let (effective_yaml, flags) = prepare_runtime_yaml(
            &profile.yaml_content,
            &effective_ov,
            &effective_dns_mode,
            &stored.settings,
        )?;
        let raw = meowz_config::parse_raw_yaml(&effective_yaml)
            .map_err(|_| anyhow!("Candidate configuration rejected during parsing"))?;
        meowz_config::resolve_outbound_tcp_keepalive(&raw)?;
        let geoip = flags
            .require_geoip
            .then(|| load_prepared_fallback_geoip(self.store.home_dir()))
            .transpose()?;
        meowz_config::build_embedded_config_with_dns(
            raw,
            self.store.home_dir(),
            PROVIDER_STARTUP_WINDOW,
            flags.dns_proxy_checks,
            geoip.as_ref(),
        )
        .await
        .map_err(|_| anyhow!("Candidate configuration rejected by engine"))?;
        Ok(())
    }

    pub(crate) async fn handle_unexpected_worker_exit(
        self: &Arc<Self>,
        exited_run_id: &str,
        reason: String,
    ) {
        let _guard = self.lifecycle_lock.lock().await;
        let matches = self
            .running
            .lock()
            .await
            .as_ref()
            .is_some_and(|h| h.run_id == exited_run_id);
        if !matches {
            return;
        }
        error!("active engine worker exited unexpectedly (run_id={exited_run_id}): {reason}");
        self.store.record_fault("TUN_WORKER_EXITED", 1);
        self.stop_locked().await;
        let mut snap = self.runtime_state.write();
        snap.state = KsuServiceState::Stopped;
        snap.last_error = Some(reason);
        snap.last_error_code = Some("worker_exited".into());
    }

    pub async fn apply_settings_patch(
        self: &Arc<Self>,
        patch: KsuSettingsPatch,
        caller: crate::peer_auth::PeerRole,
    ) -> std::result::Result<KsuStatusResponse, StoreError> {
        let _guard = self.lifecycle_lock.lock().await;
        let deferred = patch.next_route_mode.is_some();
        let immediate = patch.route_mode.is_some() || patch.clear_route_mode == Some(true);
        let policy = patch
            .per_app
            .as_ref()
            .map(|policy| build_per_app_policy(policy, &self.packages))
            .transpose()
            .map_err(|e| StoreError::InvalidInput(format!("Per-app policy unresolved: {e}")))?;
        let (updated, prev) = self.store.patch_settings(patch)?;
        let next = &updated.settings;
        if immediate || deferred {
            // Audit only the authenticated socket role, normalized enum and
            // revision numbers. Request bodies may contain private data.
            info!(?caller, deferred, from_revision=updated.revision-1, to_revision=updated.revision,
                previous=?prev.route_mode, saved=?next.route_mode, "Route preference persisted");
        }
        {
            let mut snap = self.runtime_state.write();
            snap.desired_mode = next.mode;
            if self.running.try_lock().is_ok_and(|g| g.is_none()) {
                snap.actual_ports = KsuActualPortsDto {
                    mixed_port: next.mixed_port,
                    tproxy_port: next.tproxy_port,
                };
            }
        }
        let mut apply_error: Option<String> = None;
        let running_profile = self.running.lock().await.as_ref().map(|h| h.profile_id);
        if let Some(pid) = running_profile {
            let restart_needed = prev.mode != next.mode
                || prev.mixed_port != next.mixed_port
                || prev.inherit_mixed_port != next.inherit_mixed_port
                || prev.tproxy_port != next.tproxy_port
                || prev.system_proxy_auto_set != next.system_proxy_auto_set
                || prev.tun_address_plan != next.tun_address_plan
                || (next.mode == KsuProxyMode::Tun
                    && policy.as_ref().is_some_and(|(filter, _)| {
                        prev.per_app != next.per_app
                            || self.running.try_lock().map_or(true, |run| {
                                run.as_ref()
                                    .is_none_or(|h| h.installed_apps.filter != *filter)
                            })
                    }));
            if restart_needed {
                self.stop_locked().await;
                if let Err(err) = self.start_or_retry_locked(Some(pid)).await {
                    let msg = format!("{err:#}");
                    warn!("restart after settings change failed: {msg}");
                    apply_error = Some(msg);
                }
            } else {
                let mut guard = self.running.lock().await;
                if let Some(handle) = guard.as_mut() {
                    if immediate {
                        let mode = parse_tunnel_mode(next.route_mode.as_deref());
                        handle.tunnel.set_mode(mode);
                    }
                    if let Some((filter, predicate)) = policy {
                        let result = handle
                            .installed_apps
                            .apply(&next.per_app, filter, |filter| {
                                if handle.actual_mode == KsuProxyMode::Tproxy {
                                    let fw = handle.tproxy_firewall.as_mut().ok_or_else(|| {
                                        std::io::Error::other("Firewall unavailable")
                                    })?;
                                    fw.update(build_tproxy_firewall_plan(
                                        &self.daemon_cfg,
                                        next.tproxy_port,
                                        handle.use_v6,
                                        &handle.effective_flags,
                                        filter.clone(),
                                        &handle.bypass,
                                    ))?;
                                }
                                Ok(())
                            });
                        let mut snap = self.runtime_state.write();
                        if let Err(err) = result {
                            let msg = format!("live TPROXY firewall update failed: {err}");
                            warn!("{msg}");
                            snap.last_error = Some(msg.clone());
                            snap.last_error_code = Some("apply_failed".into());
                            apply_error = Some(msg);
                        } else {
                            handle
                                .tunnel
                                .set_direct_bypass_predicate(handle.lan.origins.wrap(predicate));
                            if snap.last_error_code.as_deref() == Some("apply_failed") {
                                snap.last_error = None;
                                snap.last_error_code = None;
                            }
                        }
                    }
                }
            }
        }
        let lan_changed = prev.allow_lan != next.allow_lan
            || prev.forward_enabled != next.forward_enabled
            || prev.lan_interfaces != next.lan_interfaces
            || prev.forward_interfaces != next.forward_interfaces;
        if lan_changed && running_profile.is_some() && apply_error.is_none() {
            let mut guard = self.running.lock().await;
            if let Some(h) = guard.as_mut() {
                h.lan.settings = next.clone();
                h.lan.settings.mixed_port = h.effective_mixed_port;
                let observed = Self::sample_interfaces().await;
                let mut result = self.refresh_lan(h, observed.clone()).await;
                let mut rejected = false;
                if let Some(restored) = result.rollback(&prev, next) {
                    // The other card, mode, ports and per-app policy may already
                    // have committed. Roll back only this failed field group.
                    if let Err(e) = self
                        .store
                        .revert_settings(updated.revision, restored.clone())
                    {
                        drop(guard);
                        self.stop_locked().await;
                        return Err(e);
                    }
                    rejected = true;
                    if !result.withdrawal_pending {
                        h.lan.settings = restored;
                        h.lan.settings.mixed_port = h.effective_mixed_port;
                        result = self.refresh_lan(h, observed).await;
                    }
                }
                drop(guard);
                if result.withdrawal_pending {
                    self.stop_locked().await;
                    let mut status = self.status();
                    status.apply_error =
                        Some("Forwarding withdrawal failed; check pending cleanup".into());
                    return Ok(status);
                }
                if rejected {
                    let mut status = self.status();
                    status.apply_error =
                        Some("LAN update rejected; check interface and listener state".into());
                    return Ok(status);
                }
            }
        }
        // The core may be shutting down after a partial dual-stack update.
        // Do not advertise a still-running installation with unknown policy.
        if let Some(message) = apply_error.as_ref() {
            if self.running.lock().await.is_some() {
                self.stop_locked().await;
                let mut snap = self.runtime_state.write();
                snap.last_error = Some(message.clone());
                snap.last_error_code = Some("apply_failed".into());
            }
        }
        let mut status = self.status();
        status.apply_error = apply_error;
        Ok(status)
    }

    async fn start_locked(self: &Arc<Self>, profile_id: Option<i64>) -> Result<KsuStatusResponse> {
        if let Some(current) = self.running_profile_id().await {
            if profile_id.is_none() || profile_id == Some(current) {
                return Ok(self.status());
            }
        }
        if self.runtime_state.read().startup.phase == "recovery_blocked" {
            self.tproxy_lease
                .retry()
                .map_err(|_| StartIssue::Recovery)?;
            crate::android_net::cleanup_owned_network_state(
                self.store.data_dir(),
                &self.daemon_cfg,
            )
            .map_err(|_| StartIssue::Recovery)?;
        }
        self.replace_running_locked(
            self.resolve_profile(profile_id)
                .map_err(|_| StartIssue::Profile)?,
            false,
        )
        .await?;
        Ok(self.status())
    }

    async fn replace_running_locked(
        self: &Arc<Self>,
        candidate: KsuProfileDto,
        changed: bool,
    ) -> Result<KsuProfileDto> {
        let previous = self
            .running
            .lock()
            .await
            .as_ref()
            .map(|h| h.profile.clone());
        if previous.is_some() {
            // A bad candidate must not tear down the working installation.
            self.prevalidate_candidate(&candidate).await?;
            self.stop_locked().await;
        }
        match self.start_candidate_locked(candidate, Some(changed)).await {
            Ok(profile) => Ok(profile),
            Err(err) => {
                let Some(previous) = previous else {
                    return Err(err);
                };
                // The previous document and selection remain authoritative
                // until the new engine has started and its index has committed.
                let restore_failure = self.start_candidate_locked(previous, None).await.err();
                Err(self
                    .runtime_state
                    .write()
                    .replacement_failure(err, restore_failure))
            }
        }
    }

    async fn start_candidate_locked(
        self: &Arc<Self>,
        mut profile: KsuProfileDto,
        publish: Option<bool>,
    ) -> Result<KsuProfileDto> {
        self.tproxy_lease
            .retry()
            .map_err(|_| StartIssue::Recovery)?;
        crate::android_net::cleanup_owned_network_state(self.store.data_dir(), &self.daemon_cfg)
            .map_err(|_| StartIssue::Recovery)?;
        let settings = self.store.load_settings()?.settings;
        let run_id = Uuid::new_v4().to_string();
        let mixed = Arc::new(RwLock::new(MixedStatus::Starting));
        {
            let mut snap = self.runtime_state.write();
            snap.startup = Default::default();
            snap.state = KsuServiceState::Connecting;
            snap.run_id = Some(run_id.clone());
            snap.mixed = Arc::clone(&mixed);
            snap.profile_id = Some(profile.id);
            snap.profile_name = profile.name.clone();
            snap.desired_mode = settings.mode;
            snap.actual_mode = None;
            snap.actual_firewall_v4 = None;
            snap.actual_firewall_v6 = None;
            snap.tun_addresses = None;
            snap.system_proxy_applied = false;
            snap.last_error = None;
            snap.last_error_code = None;
        }

        let result = self
            .boot_engine(&profile, &settings, run_id.clone(), Arc::clone(&mixed))
            .await;
        match result {
            Ok(mut handle) => {
                let actual_mode = handle.actual_mode;
                let fw_v4 = handle
                    .tproxy_firewall
                    .as_ref()
                    .and_then(|f| f.active_backends().0)
                    .map(|b| backend_name(b).to_owned());
                let fw_v6 = handle
                    .tproxy_firewall
                    .as_ref()
                    .and_then(|f| f.active_backends().1)
                    .map(|b| backend_name(b).to_owned());
                let system_proxy_applied = handle
                    .system_proxy_guard
                    .as_ref()
                    .is_some_and(SystemProxyGuard::is_active);
                let tun_addresses = handle.tun_addresses.clone();
                let started_at = now_millis();
                if settings.allow_lan || settings.forward_enabled {
                    let links = Self::sample_interfaces().await;
                    if self
                        .refresh_lan(&mut handle, links)
                        .await
                        .withdrawal_pending
                    {
                        *self.running.lock().await = Some(handle);
                        self.stop_locked().await;
                        return Err(StartIssue::Recovery.into());
                    }
                }
                // Do not publish the profile or router until the old LAN
                // lease has verifiably retired. Recovery otherwise boots B
                // from disk while the rollback is running A.
                if let Some(changed) = publish {
                    match self.store.publish_profile(&handle.profile, true, changed) {
                        Ok(saved) => {
                            profile = saved;
                            handle.profile = profile.clone();
                        }
                        Err(err) => {
                            *self.running.lock().await = Some(handle);
                            self.stop_locked().await;
                            return Err(err.into());
                        }
                    }
                }
                // Claim the backing file only after the candidate has committed.
                handle.tunnel.resolver().activate_fake_ip_persistence();
                *self.active_clash_router.write() = Some(handle.clash_router.clone());
                *self.running.lock().await = Some(handle);
                {
                    let mut snap = self.runtime_state.write();
                    snap.state = KsuServiceState::Connected;
                    snap.actual_mode = Some(actual_mode);
                    snap.actual_firewall_v4 = fw_v4;
                    snap.actual_firewall_v6 = fw_v6;
                    snap.actual_ports = KsuActualPortsDto {
                        mixed_port: settings.mixed_port,
                        tproxy_port: settings.tproxy_port,
                    };
                    snap.system_proxy_applied = system_proxy_applied;
                    snap.tun_addresses = tun_addresses;
                    snap.started_at = started_at;
                    snap.traffic = KsuTrafficSummaryDto::default();
                    snap.session_stats = Some(KsuSessionStatsDto {
                        started_at,
                        wifi_ethernet: ByteTotalsDto::default(),
                        cellular: ByteTotalsDto::default(),
                        other: ByteTotalsDto::default(),
                    });
                }
                Ok(profile)
            }
            Err(err) => {
                // Rollback already joined our listeners. Keep failure and
                // explicit disablement for diagnostics, never a live receipt.
                let mut mixed = mixed.write();
                if !matches!(*mixed, MixedStatus::Failed { .. } | MixedStatus::Disabled) {
                    *mixed = MixedStatus::Inactive;
                }
                drop(mixed);
                let err = public_start_error(err, !profile.url.trim().is_empty());
                error!("Engine startup stage failed: {err}");
                self.store.record_fault("TUN_TRANSITION_FAILED", 1);
                self.runtime_state.write().failure(&err);
                Err(err)
            }
        }
    }

    async fn boot_engine(
        self: &Arc<Self>,
        profile: &crate::protocol::KsuProfileDto,
        settings: &KsuSettingsDto,
        run_id: String,
        mixed: Arc<RwLock<MixedStatus>>,
    ) -> Result<RunningHandle> {
        let (uid_filter, bypass_pred) = build_per_app_policy(&settings.per_app, &self.packages)
            .context(StartIssue::PackagesUnavailable)?;
        let installed_apps = InstalledApps {
            policy: settings.per_app.clone(),
            filter: uid_filter.clone(),
        };
        let global_ov = self.store.load_override(None)?;
        let profile_ov = self.store.load_override(Some(profile.id))?;
        let effective_ov = profile_ov.with_inherited(&global_ov);
        let configured_mixed_port = settings.mixed_port;
        let legacy_port = (!settings.inherit_mixed_port).then_some(settings.mixed_port);
        let mut installed_settings = settings.clone();
        installed_settings.mixed_port = crate::config_patch::mixed_policy::resolve_mixed(
            crate::config_patch::mixed_profile_port(&profile.yaml_content)
                .context(StartIssue::Profile)?,
            effective_ov.mixed_port.or(legacy_port),
        )
        .port;
        let settings = &installed_settings;

        let dns_saved = self.store.load_dns()?;
        let (dns_mode, dns_owner) =
            if dns_saved.invalid || dns_saved.settings_json.trim().is_empty() {
                (DnsUpstreams::Inherit, None)
            } else {
                DnsUpstreams::decode_scoped(&dns_saved.settings_json)
                    .unwrap_or((DnsUpstreams::Inherit, None))
            };
        if let Err(err) = dns_mode.require_scope(dns_owner, profile.id) {
            warn!("saved DNS scope mismatch ({err}); falling back to inherit");
        }
        let effective_dns_mode = if dns_mode.require_scope(dns_owner, profile.id).is_ok() {
            dns_mode
        } else {
            DnsUpstreams::Inherit
        };

        let (effective_yaml, effective_flags) = prepare_runtime_yaml(
            &profile.yaml_content,
            &effective_ov,
            &effective_dns_mode,
            settings,
        )
        .context(StartIssue::Profile)?;
        let raw_cfg = meowz_config::parse_raw_yaml(&effective_yaml).context(StartIssue::Profile)?;
        let keepalive =
            meowz_config::resolve_outbound_tcp_keepalive(&raw_cfg).context(StartIssue::Profile)?;

        let home = self.store.home_dir().to_path_buf();
        let data_dir = self.store.data_dir().to_path_buf();
        let prepared_geoip = if effective_flags.require_geoip {
            Some(load_prepared_fallback_geoip(&home).context(StartIssue::GeoIp)?)
        } else {
            None
        };

        // Fail fast on port conflicts before mutating globals, firewall rules,
        // routing tables, or Android system proxy settings.
        preflight_check_ports(settings, effective_flags.ipv6_enabled)
            .context(StartIssue::Listener)?;
        let bypass = BypassSnapshot::read(&self.daemon_cfg, settings.mode, &effective_flags)
            .context(StartIssue::NetworkUnavailable)?;

        meowz_common::set_home_dir(home.clone());
        let protector = AndroidMarkProtector {
            bypass_mark: self.daemon_cfg.bypass_mark,
        };
        #[cfg(target_os = "android")]
        meowz_common::set_socket_protector(Arc::new(protector));
        #[cfg(not(target_os = "android"))]
        protector.assert_disjoint_from_netd();
        let protect_fn = protector.as_protect_fn();

        let initial_tz = detect_local_time_zone();
        let initial_net = detect_active_network(self.daemon_cfg.bypass_mark);
        meowz_common::traffic_ledger::set_time_zone(initial_tz);
        meowz_common::traffic_ledger::set_interface(initial_net.ledger_label());

        meowz_common::logbook::apply(meowz_config::raw::RawLogbook::enabled(
            raw_cfg.logbook.as_ref(),
        ));
        if let Some(err) = meowz_common::logbook::init_error() {
            error!("{err}");
            self.store.record_fault("LOGBOOK_INIT_FAILED", 1);
        }
        meowz_common::traffic_ledger::apply(
            meowz_config::raw::RawTrafficLedger::enabled(raw_cfg.traffic_ledger.as_ref()),
            meowz_config::raw::RawTrafficLedger::options(raw_cfg.traffic_ledger.as_ref()),
        );
        if let Some(err) = meowz_common::traffic_ledger::init_error() {
            error!("{err}");
            self.store.record_fault("TRAFFIC_LEDGER_INIT_FAILED", 1);
        }
        meowz_common::dial::set_tcp_concurrent(meowz_config::effective_tcp_concurrent(
            raw_cfg.tcp_concurrent,
        ));
        meowz_common::set_outbound_tcp_keepalive(keepalive);
        meowz_proxy::health::set_unified_delay(raw_cfg.unified_delay.unwrap_or(false));
        meowz_common::enable_inbound_process_info();

        let owner_lookup = Arc::new(AndroidOwnerLookup::new(Arc::clone(&self.packages)));
        let config = match meowz_config::build_embedded_config_with_dns(
            raw_cfg,
            &home,
            PROVIDER_STARTUP_WINDOW,
            effective_flags.dns_proxy_checks,
            prepared_geoip.as_ref(),
        )
        .await
        {
            Ok(cfg) => cfg,
            Err(err) => {
                cleanup_globals_after_failed_boot();
                return Err(err).context(StartIssue::Engine);
            }
        };

        let mut tunnel = Tunnel::new_with_policy_and_owner(
            Arc::clone(&config.dns.resolver_slot),
            config.direct_policy.clone(),
            Some(owner_lookup),
        );
        tunnel.set_dns_proxy_checks(effective_flags.dns_proxy_checks);

        let host_hook: Option<Arc<dyn meowz_common::HostResolver>> =
            if config.dns.enabled || cfg!(target_os = "android") {
                Some(Arc::new(
                    meowz_dns::ResolverHostHook::new_with_proxy_resolver(
                        Arc::clone(&config.dns.resolver),
                        config.dns.proxy_resolver.clone(),
                    ),
                ))
            } else {
                None
            };
        let resolver_lease = match HostResolverLease::claim_optional(host_hook) {
            Ok(lease) => lease,
            Err(err) => {
                cleanup_globals_after_failed_boot();
                return Err(err.into());
            }
        };
        tunnel.set_host_resolver_publisher(resolver_lease.publisher());
        tunnel.set_selection_backing(Arc::clone(&config.selection));
        tunnel.set_dialer_registry(config.provider_dialer_registry.clone());
        tunnel.set_dns_outbound_cell(Arc::clone(&config.provider_dns_cell));
        tunnel.set_mode(config.general.mode);
        tunnel.set_connection_notes(config.general.connection_notes);
        tunnel.set_tcp_idle_timeout(config.general.tcp_idle_timeout);
        tunnel.set_process_lookup_mode(config.general.find_process_mode);

        let origins = crate::lan::Origins::default();
        tunnel.set_direct_bypass_predicate(origins.wrap(bypass_pred));

        tunnel.update_routing(
            config.proxies,
            config.rules,
            config.sub_rules,
            config.dialer_registry,
        );
        tunnel.spawn_background_tasks();
        {
            let _lane = meowz_api::routes::CONFIG_MUTATION.lock().await;
            meowz_api::routes::publish_respect_rules(&config.dns, &tunnel);
        }
        tunnel.reconcile_health_checks(&meowz_config::extract_health_check_specs(
            config.raw.proxy_groups.as_deref().unwrap_or(&[]),
        ));

        let raw = Arc::new(RwLock::new(config.raw));
        let proxy_providers = Arc::new(
            config
                .proxy_providers
                .into_iter()
                .collect::<DashMap<_, _>>(),
        );
        let rule_providers = Arc::new(RwLock::new(config.rule_providers));
        let proxy_refresh = Arc::new(ProxyProviderRefreshSupervisor::default());
        let rule_refresh = Arc::new(RefreshSupervisor::default());
        rule_refresh.reconcile(&rule_providers);
        proxy_refresh.reconcile(&proxy_providers, raw.read().proxy_providers.as_ref());
        config.dropped_providers.record();

        let (log_tx, _) = broadcast::channel(256);
        let api_shutdown = CancellationToken::new();
        let api_server = ApiServer::new(
            tunnel.clone(),
            None,
            None,
            config.api.cors.clone(),
            None,
            Arc::clone(&raw),
            log_tx,
            Arc::clone(&proxy_providers),
            Arc::clone(&rule_providers),
            Arc::clone(&rule_refresh),
            Arc::clone(&proxy_refresh),
            Vec::new(),
            None,
            Arc::default(),
            config.provider_dialer_registry.clone(),
            None,
        )
        .with_managed_effective_config()
        .with_shutdown_token(api_shutdown.clone());

        let sniffer = Arc::new(SnifferRuntime::new(tproxy_sniffer_config(
            &raw.read(),
            config.sniffer,
        )));

        let mut flag_bits = 0u32;
        if effective_flags.dns_hijacking {
            flag_bits |= DNS_HIJACK;
        }
        if effective_flags.block_udp_443 {
            flag_bits |= BLOCK_UDP_443;
        }
        let forwarding_flags = Arc::new(AtomicU32::new(flag_bits));

        let stop_token = CancellationToken::new();
        let mut tasks = JoinSet::new();
        let mut tproxy_firewall = None;
        let mut tun_guard = None;
        let mut tun_addresses = None;
        let mut system_proxy_guard = None;
        let mut use_v6 = effective_flags.ipv6_enabled;

        // Use an async block so `?` inside any branch always flows into the
        // centralized rollback block below instead of returning early.
        let setup_res: Result<()> = async {
            if !installed_apps.is_current(&self.packages) {
                return Err(StartIssue::PackagesChanged.into());
            }
            match settings.mode {
                KsuProxyMode::Tproxy => {
                    let (caps, caps_dto) = probe_capabilities(&self.daemon_cfg);
                    *self.capabilities.write() = caps_dto;
                    use_v6 = effective_flags.ipv6_enabled && caps.v6.is_some();
                    let addr_v4 =
                        SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), settings.tproxy_port);
                    let tcp_v4 = bind_tcp_with_options(addr_v4, true, true, Some(&protect_fn))
                        .map_err(|e| map_bind_err(e, addr_v4, "TCP", "tproxy"))?;
                    let listener_v4 = TProxyListener::new(
                        tunnel.clone(),
                        addr_v4,
                        false,
                        None,
                        "ksu-tproxy-v4".into(),
                    )
                    .with_sniffer(Arc::clone(&sniffer))
                    .with_firewall(false)
                    .with_transparent(true)
                    .with_udp(true, Duration::from_secs(60))
                    .with_forwarding_flags(Arc::clone(&forwarding_flags))
                    .with_v6_only(true)
                    .with_socket_protect(protect_fn.clone())
                    .prepare(addr_v4)
                    .await
                    .map_err(|e| map_prepare_err(e, addr_v4, "UDP", "tproxy"))?;

                    let mut v6_pair = None;
                    if use_v6 {
                        let addr_v6 =
                            SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), settings.tproxy_port);
                        let tcp_v6 = bind_tcp_with_options(addr_v6, true, true, Some(&protect_fn));
                        match optional_v6_tcp(tcp_v6, addr_v6)? {
                            Some(tcp_v6) => {
                                let listener_v6 = TProxyListener::new(
                                    tunnel.clone(),
                                    addr_v6,
                                    false,
                                    None,
                                    "ksu-tproxy-v6".into(),
                                )
                                .with_sniffer(Arc::clone(&sniffer))
                                .with_firewall(false)
                                .with_transparent(true)
                                .with_udp(true, Duration::from_secs(60))
                                .with_forwarding_flags(Arc::clone(&forwarding_flags))
                                .with_v6_only(true)
                                .with_socket_protect(protect_fn.clone())
                                .prepare(addr_v6)
                                .await
                                .map_err(|e| map_prepare_err(e, addr_v6, "UDP", "tproxy"))?;
                                v6_pair = Some((listener_v6, tcp_v6));
                            }
                            None => use_v6 = false,
                        }
                    }

                    let plan = build_tproxy_firewall_plan(
                        &self.daemon_cfg,
                        settings.tproxy_port,
                        use_v6,
                        &effective_flags,
                        uid_filter,
                        &bypass,
                    );
                    let pref = firewall_pref_from_str(&self.daemon_cfg.firewall_backend);
                    tproxy_firewall = Some(
                        self.tproxy_lease
                            .apply(&data_dir, plan, pref)
                            .context(StartIssue::Firewall)?,
                    );

                    spawn_scoped_tproxy(
                        &mut tasks,
                        Arc::clone(self),
                        run_id.clone(),
                        listener_v4,
                        tcp_v4,
                        stop_token.clone(),
                    );
                    if let Some((l6, t6)) = v6_pair {
                        spawn_scoped_tproxy(
                            &mut tasks,
                            Arc::clone(self),
                            run_id.clone(),
                            l6,
                            t6,
                            stop_token.clone(),
                        );
                    }
                    if let Some(tcp) = bind_mixed_listener(settings, &mixed).await? {
                        spawn_scoped_mixed_listener(
                            &mut tasks,
                            (&config.auth, &config.listeners.lan_acl_slot),
                            tunnel.clone(),
                            tcp,
                            stop_token.clone(),
                            Arc::clone(&mixed),
                            None,
                        );
                    }
                }
                KsuProxyMode::Tun => {
                    let tun_plan = selected_tun_plan(settings)?;
                    let device = KernelTunDevice::open().context(StartIssue::Tun)?;
                    let guard = match KernelTunGuard::setup(
                        &data_dir,
                        device.name(),
                        &tun_plan,
                        use_v6,
                        &self.daemon_cfg,
                        &effective_flags,
                        &uid_filter,
                        &bypass,
                    ) {
                        Ok(g) => g,
                        Err(err) => {
                            return Err(err).context(StartIssue::Tun);
                        }
                    };
                    tun_guard = Some(guard);
                    tun_addresses = Some(KsuTunAddressesDto {
                        ipv4_cidr: tun_plan.ipv4_cidr(),
                        ipv6_cidr: use_v6.then(|| tun_plan.ipv6_cidr()),
                    });

                    let tun_cfg = TunListenerConfig {
                        device: Some(device.name().to_owned()),
                        mtu: KernelTunDevice::mtu(),
                        inet4_address: tun_plan.inet4_net(),
                        inet6_address: use_v6.then(|| tun_plan.inet6_net()),
                        auto_route: false,
                        route_scope: TunRouteScope::Global,
                        route_exclude_address: Vec::new(),
                        outbound_interface: None,
                        dns_hijack: effective_flags.dns_hijacking,
                        udp_timeout: Duration::from_secs(60),
                        max_connections: 256,
                        stack: TunStack::Lwip,
                    };
                    let forwarding = TunForwarding {
                        stub: Some(IpAddr::V4(tun_plan.ipv4_dns)),
                        flags: Arc::clone(&forwarding_flags),
                        wire_dns: None,
                    };
                    let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
                    let tun_stop = stop_token.clone();
                    let tun_tunnel = tunnel.clone();
                    let exit_mgr = Arc::clone(self);
                    let exit_run_id = run_id.clone();
                    tasks.spawn(async move {
                        let res = tun_embedded::run_with_scope(
                            tun_tunnel,
                            tun_cfg,
                            forwarding,
                            device,
                            tun_stop.clone().cancelled_owned(),
                            ready_tx,
                            None,
                        )
                        .await;
                        if !tun_stop.is_cancelled() {
                            let reason = match res {
                                Ok(()) => "Kernel TUN forwarding stopped unexpectedly".into(),
                                Err(err) => format!("Kernel TUN forwarding exited: {err}"),
                            };
                            warn!("{reason}");
                            // Spawn detached so stop_locked() awaiting tasks.shutdown() cannot deadlock.
                            tokio::spawn(async move {
                                exit_mgr
                                    .handle_unexpected_worker_exit(&exit_run_id, reason)
                                    .await;
                            });
                        }
                    });
                    wait_tun_ready(ready_rx, Duration::from_secs(5))
                        .await
                        .context(StartIssue::Tun)?;
                    if let Some(tcp) = bind_mixed_listener(settings, &mixed).await? {
                        spawn_scoped_mixed_listener(
                            &mut tasks,
                            (&config.auth, &config.listeners.lan_acl_slot),
                            tunnel.clone(),
                            tcp,
                            stop_token.clone(),
                            Arc::clone(&mixed),
                            None,
                        );
                    }
                }
                KsuProxyMode::SystemProxy => {
                    let mixed_tcp = bind_mixed_listener(settings, &mixed)
                        .await?
                        .ok_or(StartIssue::MixedRequired)?;
                    spawn_scoped_mixed_listener(
                        &mut tasks,
                        (&config.auth, &config.listeners.lan_acl_slot),
                        tunnel.clone(),
                        mixed_tcp,
                        stop_token.clone(),
                        Arc::clone(&mixed),
                        Some((Arc::clone(self), run_id.clone())),
                    );
                    if settings.system_proxy_auto_set {
                        system_proxy_guard = Some(
                            SystemProxyGuard::enable(&data_dir, settings.mixed_port)
                                .context(StartIssue::SystemProxy)?,
                        );
                    }
                }
            }
            // Refuse to publish the first snapshot if installation raced
            // an interface or managed-prefix change.
            if !installed_apps.is_current(&self.packages) {
                return Err(StartIssue::PackagesChanged.into());
            }
            if BypassSnapshot::read(&self.daemon_cfg, settings.mode, &effective_flags)
                .context(StartIssue::NetworkUnavailable)?
                != bypass
            {
                return Err(StartIssue::NetworkChanged.into());
            }
            Ok(())
        }
        .await;

        if let Err(err) = setup_res {
            api_shutdown.cancel();
            stop_token.cancel();
            if let Some(fw) = tproxy_firewall.take() {
                self.tproxy_lease.release(fw);
            }
            if let Some(mut tun) = tun_guard.take() {
                match tun.teardown() {
                    Ok(()) => {}
                    Err(teardown_err) => {
                        warn!(
                            "TUN rollback teardown failed (retaining retry record): {teardown_err}"
                        );
                    }
                }
            }
            if let Some(mut sp) = system_proxy_guard.take() {
                sp.disable();
            }
            tasks.shutdown().await;
            tunnel.statistics().close_all_connections();
            tunnel.close_all_udp_sessions();
            drop(resolver_lease);
            cleanup_globals_after_failed_boot();
            return Err(if err.is::<StartIssue>() || err.is::<PortConflictError>() {
                err
            } else {
                err.context(StartIssue::Listener)
            });
        }

        // The router is published after the durable profile selection commits.
        let mut installed = profile.clone();
        installed.applied_yaml = effective_yaml;
        meowz_common::logbook::engine_started("KernelSU daemon configuration");
        meowz_config::proxy_provider::spawn_deferred_initial_fetches(&proxy_providers);

        let traffic_accountant = Arc::new(Mutex::new(TrafficAccountant::default()));
        let session_meter = Arc::new(Mutex::new(SessionNetworkMeter::new(initial_net)));

        if settings.mode != KsuProxyMode::SystemProxy {
            self.watch_exemptions(
                &mut tasks,
                run_id.clone(),
                settings.mode,
                effective_flags.clone(),
            );
        }

        // Periodic traffic sampler updating runtime snapshot & daily totals.
        // Reads lock-free monotonic `Statistics::snapshot()` so totals stay
        // fresh with zero /traffic subscribers without disturbing WS 1 Hz rates.
        {
            let mgr = Arc::clone(self);
            let sampler_tunnel = tunnel.clone();
            let sampler_run_id = run_id.clone();
            let sampler_stop = stop_token.clone();
            let accountant = Arc::clone(&traffic_accountant);
            let meter = Arc::clone(&session_meter);
            let pid = profile.id;
            let bypass_mark = self.daemon_cfg.bypass_mark;
            tasks.spawn(async move {
                let mut tick = tokio::time::interval(Duration::from_secs(2));
                tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
                let mut prev_tx = 0u64;
                let mut prev_rx = 0u64;
                let mut last_at = Instant::now();
                let mut current_tz = initial_tz;
                let mut tz_ticks = 0u32;
                loop {
                    tokio::select! {
                        biased;
                        () = sampler_stop.cancelled() => break,
                        _ = tick.tick() => {
                            // Retire this run if an uninstall/reinstall invalidated its UID rules.
                            let stale = mgr.running.try_lock().is_ok_and(|running| running.as_ref().is_some_and(|h| {
                                h.run_id == sampler_run_id && !h.installed_apps.is_current(&mgr.packages)
                            }));
                            if stale {
                                let mgr = Arc::clone(&mgr);
                                let id = sampler_run_id.clone();
                                tokio::spawn(async move {
                                    let _guard = mgr.lifecycle_lock.lock().await;
                                    if mgr.running.lock().await.as_ref().is_some_and(|h| {
                                        h.run_id == id && !h.installed_apps.is_current(&mgr.packages)
                                    }) {
                                        mgr.stop_locked().await;
                                        let mut snap = mgr.runtime_state.write();
                                        snap.last_error = Some("Package UID mapping changed or unavailable, reconnect to revalidate".into());
                                        snap.last_error_code = Some("package_mapping_changed".into());
                                    }
                                });
                            }
                            let (tx_raw, rx_raw) = sampler_tunnel.statistics().snapshot();
                            let tx = u64::try_from(tx_raw).unwrap_or(0);
                            let rx = u64::try_from(rx_raw).unwrap_or(0);
                            let dt = last_at.elapsed().as_secs_f64().max(0.1);
                            last_at = Instant::now();
                            let dtx = tx.saturating_sub(prev_tx);
                            let drx = rx.saturating_sub(prev_rx);
                            prev_tx = tx;
                            prev_rx = rx;
                            let next_net = detect_active_network(bypass_mark);
                            let (net_changed, session_snapshot) = {
                                let mut m = meter.lock();
                                m.charge(tx, rx);
                                let changed = m.set_network(next_net);
                                let started_at = mgr.runtime_state.read().started_at;
                                (changed, m.snapshot(started_at))
                            };
                            if net_changed {
                                meowz_common::traffic_ledger::set_interface(next_net.ledger_label());
                            }
                            tz_ticks = tz_ticks.wrapping_add(1);
                            if tz_ticks.is_multiple_of(15) {
                                let next_tz = detect_local_time_zone();
                                if next_tz != current_tz {
                                    current_tz = next_tz;
                                    meowz_common::traffic_ledger::set_time_zone(next_tz);
                                }
                            }
                            {
                                let mut rt = mgr.runtime_state.write();
                                rt.traffic = KsuTrafficSummaryDto {
                                    tx_rate: (dtx as f64 / dt) as u64,
                                    rx_rate: (drx as f64 / dt) as u64,
                                    tx_total: tx,
                                    rx_total: rx,
                                };
                                rt.session_stats = Some(session_snapshot);
                            }
                            flush_traffic_accounting_with_tz(&mgr.store, pid, &accountant, tx, rx, current_tz);
                        }
                    }
                }
            });
        }

        info!(
            "MeowZ engine started (mode={}, profile_id={})",
            settings.mode.as_wire(),
            profile.id
        );

        let require_geoip = effective_flags.require_geoip;
        let dns_proxy_checks = effective_flags.dns_proxy_checks;
        Ok(RunningHandle {
            lan: crate::lan::Runtime::new(
                settings,
                origins,
                tunnel.clone(),
                config.auth.clone(),
                config.listeners.lan_acl.clone(),
            ),
            profile: installed,
            clash_router: api_server.trusted_local_router(),
            run_id,
            profile_id: profile.id,
            actual_mode: settings.mode,
            configured_mixed_port,
            effective_mixed_port: settings.mixed_port,
            use_v6,
            tunnel,
            raw,
            proxy_providers,
            rule_providers,
            _proxy_refresh: proxy_refresh,
            _rule_refresh: rule_refresh,
            _resolver_lease: resolver_lease,
            _forwarding_flags: forwarding_flags,
            effective_flags,
            fallback_geoip: Arc::new(Mutex::new(prepared_geoip)),
            require_geoip,
            dns_proxy_checks,
            dns_revision: Mutex::new(1),
            network_generation: 1,
            installed_apps,
            bypass,
            tproxy_port: settings.tproxy_port,
            tproxy_firewall,
            tun_guard,
            tun_addresses,
            system_proxy_guard,
            api_shutdown,
            stop_token,
            tasks,
            traffic_accountant,
            session_meter,
        })
    }

    /// Collection runs outside the lifecycle lock. A slow sysfs or rtnetlink
    /// read must not block Stop or the traffic sampler. Only the active run can
    /// submit a changed snapshot, and only once under the lifecycle lock.
    fn watch_exemptions(
        self: &Arc<Self>,
        tasks: &mut JoinSet<()>,
        id: String,
        mode: KsuProxyMode,
        flags: crate::config_patch::EffectiveRuntimeFlags,
    ) {
        let mgr = self.clone();
        tasks.spawn(async move {
            let mut failed = false;
            loop {
                tokio::time::sleep(Duration::from_secs(2)).await;
                let sample = || {
                    let cfg = mgr.daemon_cfg.clone();
                    let flags = flags.clone();
                    tokio::task::spawn_blocking(move || BypassSnapshot::read(&cfg, mode, &flags))
                };
                let snapshot = match sample().await {
                    Ok(Ok(snapshot)) => {
                        failed = false;
                        snapshot
                    }
                    err => {
                        if !failed {
                            warn!("Cannot refresh bypass routes, keeping last confirmed plan: {err:?}");
                            mgr.store.record_fault("BYPASS_DISCOVERY_FAILED", 1);
                        }
                        failed = true;
                        continue;
                    }
                };
                let changed = mgr.running.lock().await.as_ref().is_some_and(|h|
                    h.run_id == id && h.bypass != snapshot);
                // Recheck outside both locks. A single transient or partial
                // observation cannot displace a known good installation.
                if changed && matches!(sample().await, Ok(Ok(fresh)) if fresh == snapshot) {
                    // The transition can shut down this very JoinSet. Detach
                    // before starting it, but wait here to avoid backlogging.
                    let owner = mgr.clone();
                    let token = id.clone();
                    if let Err(err) = tokio::spawn(async move {
                        owner.refresh_exemptions(&token, snapshot).await;
                    }).await {
                        error!("bypass refresh task failed: {err}");
                    }
                }
            }
        });
    }

    async fn refresh_exemptions(self: &Arc<Self>, run_id: &str, candidate: BypassSnapshot) {
        // Busy transitions invalidate this observation. Resample next tick
        // rather than queueing stale routing work behind a user command.
        let Ok(_lifecycle) = self.lifecycle_lock.try_lock() else {
            return;
        };
        let Ok(mut running) = self.running.try_lock() else {
            return;
        };
        let Some(h) = running.as_mut().filter(|h| h.run_id == run_id) else {
            return;
        };
        if h.bypass == candidate || !h.installed_apps.is_current(&self.packages) {
            return;
        }
        match h.actual_mode {
            KsuProxyMode::SystemProxy => (),
            KsuProxyMode::Tproxy => {
                let result = h.bypass.apply(candidate, |next| {
                    let fw = h
                        .tproxy_firewall
                        .as_mut()
                        .ok_or_else(|| std::io::Error::other("TPROXY unavailable"))?;
                    fw.update(build_tproxy_firewall_plan(
                        &self.daemon_cfg,
                        h.tproxy_port,
                        h.use_v6,
                        &h.effective_flags,
                        h.installed_apps.filter.clone(),
                        next,
                    ))
                });
                if let Err(err) = result {
                    drop(running);
                    self.stop_locked().await;
                    let mut snap = self.runtime_state.write();
                    snap.last_error = Some(format!("Route exemption update failed: {err}"));
                    snap.last_error_code = Some("apply_failed".into());
                }
            }
            KsuProxyMode::Tun => {
                // TUN has an exclusive fd and generation-specific chains, not
                // a live update API. Retire those before reacquiring mz0. Use
                // the installed profile without publishing a new selection.
                let profile = h.profile.clone();
                drop(running);
                self.stop_locked().await;
                if let Err(err) = self.reattach_locked(profile).await {
                    warn!("Failed to reapply TUN route exemptions: {err}");
                }
            }
        }
    }

    async fn stop_locked(self: &Arc<Self>) -> KsuStatusResponse {
        let Some(mut handle) = self.running.lock().await.take() else {
            if let Err(e) = self.tproxy_lease.retry() {
                warn!(kind = ?e.kind(), "TPROXY cleanup pending");
                self.runtime_state
                    .write()
                    .failure(&StartIssue::Recovery.into());
                return self.status();
            }
            if let Err(e) = crate::android_net::cleanup_owned_network_state(
                self.store.data_dir(),
                &self.daemon_cfg,
            ) {
                warn!(kind = ?e.kind(), "Network cleanup pending");
                self.runtime_state
                    .write()
                    .failure(&StartIssue::Recovery.into());
            } else {
                self.clear_wait();
            }
            return self.status();
        };
        self.runtime_state.write().state = KsuServiceState::Stopping;
        // 1. Detach router and cancel streaming handlers/TrafficFeed immediately.
        *self.active_clash_router.write() = None;
        handle.api_shutdown.cancel();

        // 2. Remove OS traffic-diversion guards first; retain retry state on teardown error.
        *self.lan_rows.write() = LanReceipt::default();
        if let Err(e) = handle.lan.stop(self.store.data_dir()).await {
            warn!(stage="lan_retire",kind=?e.kind(),"Forwarding withdrawal pending");
        }
        if let Some(fw) = handle.tproxy_firewall.take() {
            self.tproxy_lease.release(fw);
        }
        if let Some(mut tun) = handle.tun_guard.take() {
            match tun.teardown() {
                Ok(()) => {}
                Err(err) => warn!("TUN teardown failed (retaining retry record): {err}"),
            }
        }
        if let Some(mut sp) = handle.system_proxy_guard.take() {
            sp.disable();
        }

        // 3. Cancel listener & sampler tasks and await exit.
        handle.stop_token.cancel();
        handle.tasks.shutdown().await;

        // 4. Close remaining tunnel connections and flush final counters using shared cursor.
        let (tx_raw, rx_raw) = handle.tunnel.statistics().snapshot();
        let tx_total = u64::try_from(tx_raw).unwrap_or(0);
        let rx_total = u64::try_from(rx_raw).unwrap_or(0);
        let final_session_stats = {
            let mut m = handle.session_meter.lock();
            m.charge(tx_total, rx_total);
            let started_at = self.runtime_state.read().started_at;
            m.snapshot(started_at)
        };
        {
            let mut rt = self.runtime_state.write();
            rt.traffic.tx_total = tx_total;
            rt.traffic.rx_total = rx_total;
            rt.session_stats = Some(final_session_stats);
        }
        let tz = detect_local_time_zone();
        flush_traffic_accounting_with_tz(
            &self.store,
            handle.profile_id,
            &handle.traffic_accountant,
            tx_total,
            rx_total,
            tz,
        );
        if let Err(err) = handle.traffic_accountant.lock().retire(
            &self.store,
            &handle.run_id,
            tx_total,
            rx_total,
            tz,
        ) {
            error!("Failed preserving final daily delta for stopped run: {err:#}");
            self.store.record_fault("DAILY_TRAFFIC_WRITE_FAILED", 1);
        }
        handle.tunnel.statistics().close_all_connections();
        handle.tunnel.close_all_udp_sessions();

        // Flush the current resolver, including any live DNS replacement, after intake stops.
        let resolver = handle.tunnel.resolver();
        if !matches!(
            tokio::task::spawn_blocking(move || resolver.shutdown_fake_ip()).await,
            Ok(Ok(()))
        ) {
            warn!("Failed to persist Fake-IP mappings during shutdown");
            self.store.record_fault("FAKE_IP_PERSIST_FAILED", 1);
        }

        // 5. Drop handle to release HostResolverLease, HealthCheckSupervisor, refresh supervisors.
        drop(handle);

        // 6. Uninstall global state cleanly so a subsequent start() works identically.
        meowz_common::logbook::engine_stopped(meowz_common::logbook::Stop::Requested("ksu-daemon"));
        meowz_common::traffic_ledger::uninstall();
        meowz_common::logbook::uninstall();
        #[cfg(target_os = "android")]
        meowz_common::clear_socket_protector();

        {
            let mut snap = self.runtime_state.write();
            snap.state = KsuServiceState::Stopped;
            snap.actual_mode = None;
            snap.actual_firewall_v4 = None;
            snap.actual_firewall_v6 = None;
            snap.tun_addresses = None;
            snap.system_proxy_applied = false;
            snap.mixed = Arc::new(RwLock::new(MixedStatus::Inactive));
            snap.traffic.tx_rate = 0;
            snap.traffic.rx_rate = 0;
        }
        self.status()
    }

    // -------------------------------------------------------------------------
    // Live DNS & validation
    // -------------------------------------------------------------------------

    pub async fn validate_config(
        &self,
        yaml: &str,
        dns_settings_json: &str,
        dns_wire_override_json: &str,
    ) -> Option<String> {
        let global_ov = self.store.load_override(None).unwrap_or_default();
        let mut effective_ov = global_ov;
        if !dns_wire_override_json.trim().is_empty() {
            if let Ok(wire_val) = serde_json::from_str::<Value>(dns_wire_override_json) {
                if let Ok(override_json) = serde_json::to_string(&json!({
                    "version": 1,
                    "ipv6": "INHERIT",
                    "appQuic": "INHERIT",
                    "nameserverPolicy": wire_val.get("nameserverPolicy"),
                    "dnsIpv6": wire_val.get("ipv6"),
                    "dnsFallback": wire_val.get("fallback"),
                    "dnsBootstrap": wire_val.get("bootstrap"),
                })) {
                    if let Ok(parsed) =
                        crate::config_patch::ConfigurationOverride::decode(&override_json)
                    {
                        effective_ov = parsed;
                    }
                }
            }
        }
        let dns_mode = if dns_settings_json.trim().is_empty() {
            DnsUpstreams::Inherit
        } else {
            match DnsUpstreams::decode_scoped(dns_settings_json) {
                Ok((m, _)) => m,
                Err(e) => return Some(format!("{e:#}")),
            }
        };
        let settings = self.store.load_settings().unwrap_or_default().settings;
        let (effective_yaml, flags) =
            match prepare_runtime_yaml(yaml, &effective_ov, &dns_mode, &settings) {
                Ok(v) => v,
                Err(e) => return Some(format!("{e:#}")),
            };
        let raw = match meowz_config::parse_raw_yaml(&effective_yaml) {
            Ok(r) => r,
            Err(e) => return Some(format!("{e:#}")),
        };
        let prepared_geoip = if flags.require_geoip {
            match load_prepared_fallback_geoip(self.store.home_dir()) {
                Ok(g) => Some(g),
                Err(e) => return Some(format!("{e:#}")),
            }
        } else {
            None
        };
        match meowz_config::build_embedded_config_with_dns(
            raw,
            self.store.home_dir(),
            Duration::from_secs(2),
            flags.dns_proxy_checks,
            prepared_geoip.as_ref(),
        )
        .await
        {
            Ok(_) => None,
            Err(e) => Some(format!("{e:#}")),
        }
    }

    pub async fn validate_structure(&self, yaml: &str) -> Option<String> {
        match crate::config_patch::strip_profile_map(yaml)
            .and_then(|m| crate::config_patch::serialize_yaml_mapping(&m))
            .and_then(|s| meowz_config::parse_raw_yaml(&s))
        {
            Ok(_) => None,
            Err(e) => Some(format!("{e:#}")),
        }
    }

    pub async fn apply_dns(
        &self,
        settings_json: &str,
        selected_profile_id: i64,
        expected_run_id: Option<&str>,
    ) -> KsuDnsApplyResponse {
        let reject = |issue: DnsIssue| KsuDnsApplyResponse {
            issue: Some(issue.as_wire().into()),
            outcome: "rejected".into(),
        };
        let _lifecycle = self.lifecycle_lock.lock().await;
        let (mode, owner) = match DnsUpstreams::decode_scoped(settings_json) {
            Ok(parsed) => parsed,
            Err(_) => {
                return reject(DnsIssue::InvalidSettings);
            }
        };
        if let Err(err) = mode.require_scope(owner, selected_profile_id) {
            let issue = err
                .downcast_ref::<DnsIssue>()
                .copied()
                .unwrap_or(DnsIssue::ProfileUnavailable);
            return reject(issue);
        }
        let Some(profile) = self.store.get_profile(selected_profile_id).ok().flatten() else {
            return reject(DnsIssue::ProfileUnavailable);
        };

        let mut guard = self.running.lock().await;
        let current_run = guard.as_ref().map_or("", |h| h.run_id.as_str());
        if !profile.selected || expected_run_id.is_some_and(|id| id != current_run) {
            return reject(DnsIssue::ProfileChanged);
        }
        if let Some(handle) = guard.as_mut() {
            if handle.profile_id != selected_profile_id {
                return reject(DnsIssue::ProfileChanged);
            }
            let (Ok(global_ov), Ok(profile_ov)) = (
                self.store.load_override(None),
                self.store.load_override(Some(selected_profile_id)),
            ) else {
                return reject(DnsIssue::InvalidSettings);
            };
            let eff_ov = profile_ov.with_inherited(&global_ov);
            let policy = match eff_ov.dns_wire_override() {
                Ok(p) => p,
                Err(_) => {
                    return reject(DnsIssue::InvalidSettings);
                }
            };
            let profile_dns = crate::config_patch::strip_profile_map(&profile.yaml_content)
                .ok()
                .and_then(|mut m| m.shift_remove("dns"));
            let dns_map = match crate::config_patch::engine_dns_block(profile_dns, &mode, &policy) {
                Ok(m) => m,
                Err(_) => {
                    return reject(DnsIssue::ResolverRejected);
                }
            };
            let dns_yaml_str = match crate::config_patch::serialize_yaml_mapping(&dns_map) {
                Ok(s) => s,
                Err(_) => {
                    return reject(DnsIssue::ResolverRejected);
                }
            };
            let raw_dns = match meowz_config::parse_dns_yaml(&dns_yaml_str) {
                Ok(d) => d,
                Err(_) => {
                    return reject(DnsIssue::ResolverRejected);
                }
            };
            let expected_rev = *handle.dns_revision.lock();
            let geoip_snap = handle.fallback_geoip.lock().clone();
            let candidate = match prepare_dns_candidate(
                DnsPrepareParams {
                    tunnel: &handle.tunnel,
                    raw: &handle.raw,
                    rule_providers: &handle.rule_providers,
                    resources: self.store.home_dir(),
                    fallback_geoip: geoip_snap.as_ref(),
                    require_geoip: handle.require_geoip || policy.uses_prepared_geoip(),
                    proxy_checks: if mode.requires_profile() {
                        meowz_config::DnsProxyChecks::Primary
                    } else {
                        meowz_config::DnsProxyChecks::None
                    },
                    expected_revision: expected_rev,
                    network_generation: handle.network_generation,
                    attached: true,
                    dns_yaml: raw_dns,
                },
                || Ok((handle.network_generation, true)),
            )
            .await
            {
                Ok(c) => c,
                Err(e) => {
                    let issue = match e {
                        DnsRuntimeError::GeoIpUnavailable(_) => DnsIssue::GeoIpUnavailable,
                        DnsRuntimeError::ProxyUnavailable(_)
                        | DnsRuntimeError::ProxyUdpUnsupported(_) => DnsIssue::ProxyUnavailable,
                        DnsRuntimeError::Expired(_) | DnsRuntimeError::RequiresReattach(_) => {
                            DnsIssue::ProfileChanged
                        }
                        _ => DnsIssue::ResolverRejected,
                    };
                    return reject(issue);
                }
            };
            if !self.store.get_selected_profile().is_ok_and(|p| {
                p.is_some_and(|p| {
                    p.id == selected_profile_id && p.last_updated == profile.last_updated
                })
            }) {
                return reject(DnsIssue::ProfileChanged);
            }
            let store = Arc::clone(&self.store);
            let json_to_save = settings_json.to_owned();
            let retire = || {};
            let publish_host = |next: &meowz_config::DnsConfig| {
                let hook = Arc::new(meowz_dns::ResolverHostHook::new_with_proxy_resolver(
                    Arc::clone(&next.resolver),
                    next.proxy_resolver.clone(),
                ));
                handle.tunnel.publish_host_resolver(Some(hook));
            };
            let commit_res = commit_dns_candidate(
                DnsCommitContext {
                    tunnel: &handle.tunnel,
                    raw: &handle.raw,
                    fallback_geoip: &handle.fallback_geoip,
                    require_geoip: handle.require_geoip || policy.uses_prepared_geoip(),
                    attached: true,
                    current_revision: expected_rev,
                    network_generation: handle.network_generation,
                    retire_queries: &retire,
                    publish_host_resolver: &publish_host,
                },
                &candidate,
                || store.save_dns(json_to_save, false).is_ok(),
            );
            return match commit_res {
                Ok(next_rev) => {
                    *handle.dns_revision.lock() = next_rev;
                    handle.dns_proxy_checks = if mode.requires_profile() {
                        meowz_config::DnsProxyChecks::Primary
                    } else {
                        meowz_config::DnsProxyChecks::None
                    };
                    KsuDnsApplyResponse {
                        issue: None,
                        outcome: "applied".into(),
                    }
                }
                Err(DnsRuntimeError::PersistFailed) => reject(DnsIssue::SaveFailed),
                Err(_) => reject(DnsIssue::ProfileChanged),
            };
        }
        drop(guard);

        match self.store.save_dns(settings_json.to_owned(), false) {
            Ok(()) => KsuDnsApplyResponse {
                issue: None,
                outcome: "saved".into(),
            },
            Err(_) => reject(DnsIssue::SaveFailed),
        }
    }

    pub async fn dns_status(&self) -> Option<String> {
        let selected_id = self
            .store
            .get_selected_profile()
            .ok()
            .flatten()
            .map(|p| p.id);
        let guard = self.running.lock().await;
        let handle = guard.as_ref()?;
        let raw = handle.raw.read();
        let resolver = handle.tunnel.resolver();
        let rev = *handle.dns_revision.lock();
        let summary =
            dns_state_summary(&raw, &resolver, true, rev, handle.network_generation, true);
        let upstreams = summary.get("upstreams");
        let list_field = |key: &str| -> Vec<String> {
            upstreams
                .and_then(|u| u.get(key))
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|item| {
                            item.get("endpoint")
                                .and_then(Value::as_str)
                                .map(str::to_owned)
                        })
                        .collect()
                })
                .unwrap_or_default()
        };
        let status = json!({
            "mode": summary.get("mode").and_then(Value::as_str),
            "missingMain": false,
            "primary": list_field("primary"),
            "fallback": list_field("fallback"),
            "direct": list_field("direct"),
            "node": list_field("proxy"),
            "bootstrap": list_field("default"),
            "policyEntries": raw.dns.as_ref().and_then(|d| d.nameserver_policy.as_ref()).map_or(0, |m| m.len()),
            "runningProfileId": handle.profile_id,
            "selectedProfileId": selected_id,
            "applicability": "GLOBAL",
        });
        Some(status.to_string())
    }

    pub fn fallback_geoip_available(&self) -> bool {
        check_fallback_geoip(self.store.home_dir())
    }

    // -------------------------------------------------------------------------
    // Bounded probes
    // -------------------------------------------------------------------------

    pub async fn run_probe(&self, req: KsuProbeRequest) -> String {
        let kind = match req.kind.as_str() {
            "http-get" => ProbeKind::HttpGet,
            "udp-latency" => ProbeKind::UdpLatency,
            "nat" => ProbeKind::Nat,
            "download" => ProbeKind::Download,
            "upload" => ProbeKind::Upload,
            _ => {
                return ProbeError::new("bad-request", format!("unknown probe kind: {}", req.kind))
                    .to_json()
                    .to_string();
            }
        };
        let probe_req = ProbeRequest {
            kind,
            proxy: (!req.proxy.is_empty()).then_some(req.proxy),
            provider: None,
            url: (kind == ProbeKind::HttpGet).then_some(req.arg),
            timeout_ms: 15_000,
        };
        let cancel = {
            let mut jobs = self.probes.lock();
            jobs.retain(|_, slot| match slot {
                ProbeSlot::Cancelled(at) => at.elapsed() < Duration::from_secs(300),
                ProbeSlot::Running(_) => true,
            });
            match jobs.entry(req.id) {
                Entry::Occupied(entry) => {
                    if matches!(entry.get(), ProbeSlot::Cancelled(_)) {
                        entry.remove();
                        return ProbeError::new("cancelled", "the probe was cancelled")
                            .to_json()
                            .to_string();
                    }
                    return ProbeError::new("bad-request", "duplicate proxy probe ID")
                        .to_json()
                        .to_string();
                }
                Entry::Vacant(entry) => {
                    let token = CancellationToken::new();
                    entry.insert(ProbeSlot::Running(token.clone()));
                    token
                }
            }
        };

        let (tunnel, proxies) = {
            let guard = self.running.lock().await;
            let Some(handle) = guard.as_ref() else {
                self.probes.lock().remove(&req.id);
                return ProbeError::new("engine-stopped", "the engine is not running")
                    .to_json()
                    .to_string();
            };
            (handle.tunnel.clone(), Arc::clone(&handle.proxy_providers))
        };

        let out = match core_run_probe(&tunnel, &proxies, &probe_req, cancel).await {
            Ok(val) => val.to_string(),
            Err(err) => err.to_json().to_string(),
        };
        self.probes.lock().remove(&req.id);
        out
    }

    pub fn cancel_probe(&self, id: i64) {
        let mut jobs = self.probes.lock();
        jobs.retain(|_, slot| match slot {
            ProbeSlot::Cancelled(at) => at.elapsed() < Duration::from_secs(300),
            ProbeSlot::Running(_) => true,
        });
        match jobs.entry(id) {
            Entry::Occupied(entry) => {
                if let ProbeSlot::Running(token) = entry.get() {
                    token.cancel();
                }
            }
            Entry::Vacant(entry) => {
                entry.insert(ProbeSlot::Cancelled(Instant::now()));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Subscription fetch & background auto-update
    // -------------------------------------------------------------------------

    pub async fn fetch_subscription(
        &self,
        url: &str,
    ) -> Result<(String, KsuSubscriptionUserInfoDto)> {
        if !url::Url::parse(url).is_ok_and(|u| matches!(u.scheme(), "http" | "https")) {
            return Err(anyhow!("Invalid subscription address"));
        }
        let headers = vec![(
            "User-Agent".to_owned(),
            format!("MeowZ-KSU/{ENGINE_VERSION}"),
        )];
        let resp = meowz_config::internal_http::fetch_response(url, None, &headers)
            .await
            .map_err(subscription_download_error)?;
        let user_info = resp
            .header(meowz_config::subscription_userinfo::HEADER)
            .and_then(meowz_config::subscription_userinfo::SubscriptionUserinfo::parse)
            .map(|u| KsuSubscriptionUserInfoDto {
                upload: u.upload,
                download: u.download,
                total: u.total,
                expire: u.expire,
            })
            .unwrap_or_default();
        let yaml = String::from_utf8(resp.body)
            .map_err(|_| anyhow!("Subscription payload is not valid UTF-8"))?;
        Ok((yaml, user_info))
    }

    pub fn spawn_auto_updater(
        self: &Arc<Self>,
        shutdown: CancellationToken,
    ) -> tokio::task::JoinHandle<()> {
        let mgr = Arc::clone(self);
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(15 * 60));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            ticker.tick().await;
            loop {
                tokio::select! {
                    biased;
                    () = shutdown.cancelled() => break,
                    _ = ticker.tick() => {
                        let Ok(profiles) = mgr.store.list_profiles() else { continue };
                        let now = now_millis();
                        for profile in profiles {
                            if !profile.auto_update || profile.url.trim().is_empty() {
                                continue;
                            }
                            let interval_ms = i64::from(profile.update_interval_hours.max(1)) * 3_600_000;
                            if now.saturating_sub(profile.last_updated) < interval_ms {
                                continue;
                            }
                            let downloaded = tokio::select! {
                                biased;
                                () = shutdown.cancelled() => return,
                                result = mgr.fetch_subscription(&profile.url) => result,
                            };
                            match downloaded {
                                Ok((yaml, info)) => {
                                    if yaml.trim().is_empty() {
                                        warn!("auto-update rejected empty payload for profile {}", profile.id);
                                        mgr.store.record_fault("SUBSCRIPTION_INVALID", 1);
                                        continue;
                                    }
                                    if mgr.validate_structure(&yaml).await.is_some() {
                                        warn!("auto-update rejected invalid YAML for profile {}", profile.id);
                                        mgr.store.record_fault("SUBSCRIPTION_INVALID", 1);
                                        continue;
                                    }
                                    if shutdown.is_cancelled() {return;}
                                    match mgr.refresh_profile(&profile,&yaml,info,true).await {
                                        Ok(response) => info!("Profile {} refresh: {}",profile.id,response.outcome),
                                        Err(_) => {
                                            error!("Auto-update validation or activation failed for profile {}",profile.id);
                                            mgr.store.record_fault("SUBSCRIPTION_SAVE_FAILED", 1);
                                        }
                                    }
                                }
                                Err(err) => {
                                    warn!("auto-update failed for profile {}: {err}", profile.id);
                                }
                            }
                        }
                    }
                }
            }
        })
    }
}

fn cleanup_globals_after_failed_boot() {
    meowz_common::traffic_ledger::uninstall();
    meowz_common::logbook::uninstall();
    #[cfg(target_os = "android")]
    meowz_common::clear_socket_protector();
}

fn parse_tunnel_mode(raw: Option<&str>) -> TunnelMode {
    match raw.map(str::to_ascii_lowercase).as_deref() {
        Some("global") => TunnelMode::Global,
        Some("direct") => TunnelMode::Direct,
        _ => TunnelMode::Rule,
    }
}

fn spawn_scoped_tproxy(
    tasks: &mut JoinSet<()>,
    mgr: Arc<EngineManager>,
    run_id: String,
    listener: TProxyListener,
    tcp: tokio::net::TcpListener,
    stop: CancellationToken,
) {
    tasks.spawn(async move {
        tokio::select! {
            biased;
            () = stop.cancelled() => {}
            res = listener.run_on_scoped(tcp) => {
                if let Err(err) = res {
                    let reason = format!("TPROXY listener exited: {err}");
                    warn!("{reason}");
                    if !stop.is_cancelled() {
                        tokio::spawn(async move {
                            mgr.handle_unexpected_worker_exit(&run_id, reason).await;
                        });
                    }
                }
            }
        }
    });
}

fn optional_v6_tcp<T>(bind: std::io::Result<T>, addr: SocketAddr) -> Result<Option<T>> {
    match bind {
        Ok(listener) => Ok(Some(listener)),
        // The probe releases its socket. If another owner binds before us,
        // use the same rollback path as IPv4 instead of claiming success.
        Err(err) if err.kind() == std::io::ErrorKind::AddrInUse => {
            Err(map_bind_err(err, addr, "TCP", "tproxy"))
        }
        Err(err) => {
            warn!("IPv6 TPROXY listener unavailable: {err}");
            Ok(None)
        }
    }
}

fn map_bind_err(
    err: std::io::Error,
    addr: SocketAddr,
    proto: &'static str,
    role: &'static str,
) -> anyhow::Error {
    if err.kind() == std::io::ErrorKind::AddrInUse {
        PortConflictError {
            port: addr.port(),
            proto,
            role,
            bind_addr: addr,
        }
        .into()
    } else {
        anyhow!("bind {role} {proto} socket {addr}: {err}")
    }
}

fn map_prepare_err(
    err: Box<dyn std::error::Error + Send + Sync>,
    addr: SocketAddr,
    proto: &'static str,
    role: &'static str,
) -> anyhow::Error {
    let root: &(dyn std::error::Error + 'static) = err.as_ref();
    if std::iter::successors(Some(root), |cause| cause.source()).any(|cause| {
        cause
            .downcast_ref::<std::io::Error>()
            .is_some_and(|e| e.kind() == std::io::ErrorKind::AddrInUse)
    }) {
        PortConflictError {
            port: addr.port(),
            proto,
            role,
            bind_addr: addr,
        }
        .into()
    } else {
        anyhow!("prepare {role} {proto} listener {addr}: {err}")
    }
}

async fn bind_mixed_listener(
    settings: &KsuSettingsDto,
    state: &RwLock<MixedStatus>,
) -> Result<Option<tokio::net::TcpListener>> {
    if settings.mixed_port == 0 {
        *state.write() = MixedStatus::Disabled;
        if settings.mode == KsuProxyMode::SystemProxy {
            return Err(StartIssue::MixedRequired.into());
        }
        return Ok(None);
    }
    let address = mixed_bind_addr(settings);
    match tokio::net::TcpListener::bind(address).await {
        Ok(listener) => {
            *state.write() = MixedStatus::Listening(listener.local_addr()?);
            Ok(Some(listener))
        }
        Err(error) => {
            let errno = error.raw_os_error();
            *state.write() = MixedStatus::Failed {
                stage: "bind",
                address,
                errno,
            };
            warn!(%address, errno, "Mixed bind failed");
            if settings.mode == KsuProxyMode::SystemProxy {
                let error = map_bind_err(error, address, "TCP", "mixed");
                if error.is::<PortConflictError>() {
                    Err(error)
                } else {
                    Err(error.context(StartIssue::Listener))
                }
            } else {
                Ok(None)
            }
        }
    }
}

fn spawn_scoped_mixed_listener(
    tasks: &mut JoinSet<()>,
    access: (&Arc<meowz_common::AuthConfig>, &meowz_common::LanAclSlot),
    tunnel: Tunnel,
    tcp: tokio::net::TcpListener,
    stop: CancellationToken,
    mixed: Arc<RwLock<MixedStatus>>,
    required: Option<(Arc<EngineManager>, String)>,
) {
    let addr = mixed.read().bound_address().expect("bound Mixed socket");
    let listener = MixedListener::new(tunnel, addr, "ksu-mixed".into())
        .with_auth(Arc::clone(access.0))
        .with_lan_acl_slot(Arc::clone(access.1));
    tasks.spawn(async move {
        tokio::select! {
            biased;
            () = stop.cancelled() => {}
            result = listener.run_on_scoped(tcp) => {
                if stop.is_cancelled() {
                    return;
                }
                let errno = result.err()
                    .and_then(|error| error.downcast::<std::io::Error>().ok())
                    .and_then(|error| error.raw_os_error());
                *mixed.write() = MixedStatus::Failed { stage: "serve", address: addr, errno };
                warn!(address = %addr, errno, "Mixed worker stopped");
                if let Some((mgr, run_id)) = required {
                    tokio::spawn(async move {
                        mgr.handle_unexpected_worker_exit(&run_id, "Required Mixed listener exited".into()).await;
                    });
                }
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn mixed_socket_conflict_is_raised_only_for_dependent_system_proxy() {
        let holder = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = holder.local_addr().unwrap();
        let mut settings = KsuSettingsDto {
            mixed_port: address.port(),
            ..Default::default()
        };
        let state = RwLock::new(MixedStatus::Starting);
        for mode in [
            KsuProxyMode::Tproxy,
            KsuProxyMode::Tun,
            KsuProxyMode::SystemProxy,
        ] {
            settings.mode = mode;
            let result = bind_mixed_listener(&settings, &state).await;
            if mode == KsuProxyMode::SystemProxy {
                assert!(result.unwrap_err().is::<PortConflictError>());
            } else {
                assert!(result.unwrap().is_none());
            }
            assert_eq!(
                *state.read(),
                MixedStatus::Failed {
                    stage: "bind",
                    address,
                    errno: Some(libc::EADDRINUSE),
                }
            );
        }
        drop(holder);
        let tcp = bind_mixed_listener(&settings, &state)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(state.read().bound_address(), Some(address));
        drop(tcp);
        settings.mixed_port = 0;
        let error = bind_mixed_listener(&settings, &state).await.unwrap_err();
        let public = public_start_error(error, true);
        assert_eq!(
            public.downcast_ref::<StartIssue>(),
            Some(&StartIssue::MixedRequired)
        );
        assert_eq!(*state.read(), MixedStatus::Disabled);
        settings.mode = KsuProxyMode::Tproxy;
        assert!(bind_mixed_listener(&settings, &state)
            .await
            .unwrap()
            .is_none());
        assert_eq!(*state.read(), MixedStatus::Disabled);
    }

    #[test]
    fn tproxy_sniffer_default_preserves_explicit_profile_controls() {
        // Exercise exactly the YAML filtering step used by boot_engine.
        // Parsing the input directly missed profiles being silently changed.
        let effective = |profile| {
            let (yaml, _) = prepare_runtime_yaml(
                profile,
                &Default::default(),
                &DnsUpstreams::Inherit,
                &Default::default(),
            )
            .unwrap();
            let raw = meowz_config::parse_raw_yaml(&yaml).unwrap();
            let parsed = meowz_config::sniffer_config_from_raw(&raw).unwrap();
            tproxy_sniffer_config(&raw, parsed)
        };
        let cfg = effective("mode: rule\n");
        assert!(cfg.enable && !cfg.override_destination);
        assert!(cfg.tls_ports.contains(&443) && cfg.http_ports.contains(&80));
        assert_eq!(cfg.quic_ports, vec![443]);
        for yaml in ["sniffer:\n  enable: false\n", "tproxy-sni: false\n"] {
            assert!(!effective(yaml).enable);
        }
        let custom =
            effective("sniffer:\n  enable: true\n  sniff:\n    TLS:\n      ports: [9443]\n");
        assert!(custom.enable);
        assert_eq!(custom.tls_ports, vec![9443]);
    }

    #[test]
    fn late_ipv6_tcp_collision_is_fatal_but_unavailable_ipv6_can_fall_back() {
        use std::io::ErrorKind;

        let addr = SocketAddr::from((Ipv6Addr::LOCALHOST, 7893));
        assert_eq!(optional_v6_tcp(Ok(42), addr).unwrap(), Some(42));
        assert!(
            optional_v6_tcp::<()>(Err(ErrorKind::AddrNotAvailable.into()), addr)
                .unwrap()
                .is_none()
        );
        let err = optional_v6_tcp::<()>(Err(ErrorKind::AddrInUse.into()), addr).unwrap_err();
        let conflict = err.downcast_ref::<PortConflictError>().unwrap();
        assert_eq!(conflict.bind_addr, addr);
        assert_eq!((conflict.proto, conflict.role), ("TCP", "tproxy"));
    }

    #[test]
    fn udp_conflicts_need_typed_evidence_even_with_listener_context() {
        let addr = SocketAddr::from((Ipv6Addr::LOCALHOST, 7893));
        let plain = Box::new(std::io::Error::from(std::io::ErrorKind::AddrInUse));
        assert!(map_prepare_err(plain, addr, "UDP", "tproxy").is::<PortConflictError>());
        let wrapped = anyhow::Error::new(std::io::Error::from(std::io::ErrorKind::AddrInUse))
            .context("transparent UDP bind")
            .into_boxed_dyn_error();
        let err = map_prepare_err(wrapped, addr, "UDP", "tproxy");
        assert_eq!(
            err.downcast_ref::<PortConflictError>().unwrap().proto,
            "UDP"
        );
        assert!(
            !map_prepare_err("address already in use".into(), addr, "UDP", "tproxy")
                .is::<PortConflictError>()
        );
    }

    #[test]
    fn lan_receipts_require_the_applied_policy_even_while_disabling() {
        let receipt = LanReceipt::default();
        let mut changed = KsuSettingsDto {
            forward_enabled: true,
            ..Default::default()
        };
        assert!(!receipt.matches(&changed));
        let live = LanReceipt {
            applied: changed.clone(),
            rows: Vec::new(),
        };
        changed.route_mode = Some("rule".into());
        assert!(live.matches(&changed));
        changed.tproxy_port += 1;
        assert!(!live.matches(&changed));
        assert!(!live.matches(&KsuSettingsDto::default()));
    }

    #[test]
    fn subscription_and_recovery_keep_the_port_cause_separate_from_recovery_state() {
        let conflict = |port| {
            let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
            map_bind_err(std::io::ErrorKind::AddrInUse.into(), addr, "TCP", "mixed")
                .context("SECRET candidate")
        };
        let mut snap = RuntimeSnapshot::from_settings(&KsuSettingsDto::default());
        let cold = public_start_error(conflict(7890), true);
        assert_eq!(cold.downcast_ref::<PortConflictError>().unwrap().port, 7890);
        assert!(!format!("{cold:#}").contains("SECRET"));
        for (restore_failure, code) in [
            (None, "profile_restored"),
            (Some(anyhow!("SECRET recovery")), "profile_restore_failed"),
            (Some(conflict(7891)), "profile_restore_failed"),
        ] {
            let err = snap.replacement_failure(conflict(7890), restore_failure);
            assert_eq!(err.downcast_ref::<PortConflictError>().unwrap().port, 7890);
            assert_eq!(snap.last_error_code.as_deref(), Some(code));
            assert!(!format!("{err:#}").contains("SECRET"));
            assert!(!snap.last_error.as_ref().unwrap().contains("SECRET"));
        }
        let err = snap.replacement_failure(anyhow!("SECRET startup"), Some(conflict(7891)));
        assert_eq!(err.downcast_ref::<PortConflictError>().unwrap().port, 7891);
        assert_eq!(
            snap.last_error_code.as_deref(),
            Some("profile_restore_failed")
        );
        for err in [
            public_start_error(anyhow!("SECRET subscription"), true),
            snap.replacement_failure(anyhow!("SECRET startup"), Some(anyhow!("SECRET recovery"))),
        ] {
            assert!(!err.is::<PortConflictError>());
            assert!(!format!("{err:#}").contains("SECRET"));
        }
    }

    #[test]
    fn only_an_absent_tun_plan_falls_back_to_default() {
        let mut settings = KsuSettingsDto {
            tun_address_plan: None,
            ..Default::default()
        };
        assert_eq!(
            selected_tun_plan(&settings).unwrap(),
            TunAddressPlan::default()
        );
        settings.tun_address_plan = Some(crate::protocol::KsuTunPlanDto {
            ipv4_subnet: "10.90.0.0/24".into(),
            ipv6_subnet: "fd7b::/126".into(),
        });
        assert_eq!(
            selected_tun_plan(&settings).unwrap().ipv4_cidr(),
            "10.90.0.1/24"
        );
        settings
            .tun_address_plan
            .as_mut()
            .unwrap()
            .ipv6_subnet
            .clear();
        assert!(selected_tun_plan(&settings).is_err());
    }

    #[test]
    fn failed_firewall_update_does_not_advance_installed_uids_or_skip_same_value_retry() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("packages.list");
        std::fs::write(&path, "test.package 12345").unwrap();
        let packages = PackageUidCache::new(&path);
        let desired = KsuPerAppDto {
            mode: "bypass".into(),
            packages: vec!["test.package".into()],
        };
        let mut apps = InstalledApps {
            policy: KsuPerAppDto::default(),
            filter: UidFilter::All,
        };
        let mut calls = 0;
        for attempt in 1..=2 {
            let (filter, _) = build_per_app_policy(&desired, &packages).unwrap();
            let res = apps.apply(&desired, filter, |_| {
                calls += 1;
                if calls == 1 {
                    Err(std::io::Error::other("fault"))
                } else {
                    Ok(())
                }
            });
            assert_eq!(res.is_ok(), attempt == 2);
            assert_eq!(apps.policy == desired, attempt == 2);
        }
        assert_eq!(calls, 2);
        assert!(apps.is_current(&packages));
        std::fs::write(&path, "test.package 12346").unwrap();
        assert!(!apps.is_current(&packages));
    }

    #[tokio::test]
    async fn wait_tun_ready_succeeds_only_on_explicit_signal() {
        let (tx, rx) = tokio::sync::oneshot::channel();
        tx.send(()).unwrap();
        wait_tun_ready(rx, Duration::from_secs(1)).await.unwrap();

        let (tx_drop, rx_drop) = tokio::sync::oneshot::channel::<()>();
        drop(tx_drop);
        assert!(wait_tun_ready(rx_drop, Duration::from_secs(1))
            .await
            .is_err());

        let (_tx_hold, rx_timeout) = tokio::sync::oneshot::channel::<()>();
        assert!(wait_tun_ready(rx_timeout, Duration::from_millis(25))
            .await
            .is_err());
    }

    #[test]
    fn traffic_accountant_flushes_deltas_without_double_counting() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let profile = store
            .add_profile(
                "Main".into(),
                String::new(),
                "mode: rule\n".into(),
                Default::default(),
                false,
                24,
            )
            .unwrap();
        let accountant = Mutex::new(TrafficAccountant::default());
        flush_traffic_accounting(&store, profile.id, &accountant, 100, 200);
        flush_traffic_accounting(&store, profile.id, &accountant, 130, 250);
        let updated = store.get_profile(profile.id).unwrap().unwrap();
        assert_eq!(updated.tx, 130);
        assert_eq!(updated.rx, 250);
        let daily = store.read_daily_traffic().unwrap();
        assert_eq!(daily.today.tx, 130);
        assert_eq!(daily.today.rx, 250);
    }

    #[test]
    fn unreadable_history_keeps_delta_until_one_successful_flush() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let profile = store
            .add_profile(
                "main".into(),
                String::new(),
                "mode: rule".into(),
                Default::default(),
                false,
                24,
            )
            .unwrap();
        let path = dir.path().join("state/daily_traffic.json");
        let accountant = Mutex::new(TrafficAccountant::default());
        assert_eq!(store.read_daily_traffic().unwrap().today.tx, 0);
        flush_traffic_accounting(&store, profile.id, &accountant, 100, 0);
        let history = std::fs::read(&path).unwrap();
        std::fs::write(&path, "bad history").unwrap();
        flush_traffic_accounting(&store, profile.id, &accountant, 107, 0);
        assert!(store.read_daily_traffic().is_err());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "bad history");
        assert_eq!(accountant.lock().daily_tx, 100);
        std::fs::write(&path, history).unwrap();
        for _ in 0..2 {
            flush_traffic_accounting(&store, profile.id, &accountant, 107, 0);
            let snapshot = store.read_daily_traffic().unwrap();
            assert_eq!((snapshot.today.tx, snapshot.this_month.tx), (107, 107));
            assert_eq!(store.get_profile(profile.id).unwrap().unwrap().tx, 107);
        }
    }

    #[test]
    fn stopped_run_recovers_once_after_history_is_repaired_and_daemon_reopens() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let profile = store
            .add_profile(
                "main".into(),
                String::new(),
                "mode: rule".into(),
                Default::default(),
                false,
                24,
            )
            .unwrap();
        let path = dir.path().join("state/daily_traffic.json");
        let pending = dir.path().join("state/daily_pending.json");
        let accountant = Mutex::new(TrafficAccountant::default());
        flush_traffic_accounting(&store, profile.id, &accountant, 100, 0);
        let history = std::fs::read(&path).unwrap();
        std::fs::write(&path, "unreadable").unwrap();
        flush_traffic_accounting(&store, profile.id, &accountant, 107, 9);
        accountant
            .lock()
            .retire(&store, "first", 107, 9, detect_local_time_zone())
            .unwrap();
        drop(store);
        let store = Store::open(dir.path()).unwrap();
        assert!(store.read_daily_traffic().is_err());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "unreadable");
        let retired = std::fs::read(&pending).unwrap();
        std::fs::write(&path, &history).unwrap();
        let totals = store.read_daily_traffic().unwrap().today;
        assert_eq!((totals.tx, totals.rx), (107, 9));
        assert!(!pending.exists());
        // Simulate a crash between committing the merged totals and unlinking
        // the pending file, then a second stopped run during another outage.
        std::fs::write(&pending, &retired).unwrap();
        TrafficAccountant::default()
            .retire(&store, "second", 3, 5, detect_local_time_zone())
            .unwrap();
        for _ in 0..2 {
            let totals = store.read_daily_traffic().unwrap().today;
            assert_eq!((totals.tx, totals.rx), (110, 14));
        }
        let merged = std::fs::read(&path).unwrap();
        std::fs::write(&pending, "bad pending").unwrap();
        assert!(store.add_daily_traffic(1, 2).is_err());
        assert!(TrafficAccountant::default()
            .retire(&store, "third", 1, 2, detect_local_time_zone())
            .is_err());
        assert_eq!(std::fs::read(&path).unwrap(), merged);
        assert_eq!(std::fs::read_to_string(&pending).unwrap(), "bad pending");
    }

    #[test]
    fn stale_profile_refresh_guard_rejects_url_switch_edit_and_empty_body() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let p = store
            .add_profile(
                "Sub".into(),
                "https://a.example/sub".into(),
                "mixed-port: 7890\n".into(),
                Default::default(),
                true,
                24,
            )
            .unwrap();

        // Empty body rejected.
        assert!(store.prepare_refresh(&p, "   ", None, false).is_err());

        // URL changed mid-flight A -> B: late A payload returns Superseded.
        let _b = store
            .update_profile_meta(p.id, "Sub".into(), "https://b.example/sub".into())
            .unwrap();
        let (res, _) = store
            .prepare_refresh(&p, "mixed-port: 7891\n", None, false)
            .unwrap();
        assert_eq!(res, "Superseded");
        assert_eq!(
            store.get_profile(p.id).unwrap().unwrap().yaml_content,
            "mixed-port: 7890\n"
        );

        // Local YAML edit mid-flight returns Superseded.
        let cur = store.get_profile(p.id).unwrap().unwrap();
        let edit = store
            .edited_candidate(p.id, Some("mixed-port: 7892\n"), &Default::default())
            .unwrap();
        store.publish_profile(&edit, false, true).unwrap();
        let (res2, _) = store
            .prepare_refresh(&cur, "mixed-port: 7893\n", None, false)
            .unwrap();
        assert_eq!(res2, "Superseded");
        assert_eq!(
            store.get_profile(p.id).unwrap().unwrap().yaml_content,
            "mixed-port: 7892\n"
        );
    }

    #[test]
    fn subscription_error_drops_sensitive_nested_sources() {
        let inner =
            anyhow!("bad https://USER_SECRET:PASS_SECRET@host/PATH_SECRET?token=QUERY_SECRET")
                .context("nested");
        let safe = subscription_download_error(inner);
        for text in [format!("{safe:#}"), format!("{safe:?}"), safe.to_string()] {
            assert!(text.contains("download"));
            assert!(!text.contains("SECRET"));
        }
        assert_eq!(safe.chain().count(), 1);
    }

    static ENGINE_TEST_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    #[tokio::test]
    async fn active_profile_wires_direct_policy_and_flushes_fake_ip_on_stop() {
        let _engine = ENGINE_TEST_LOCK.lock().await;
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        store
            .patch_settings(KsuSettingsPatch {
                mode: Some("system_proxy".into()),
                system_proxy_auto_set: Some(false),
                mixed_port: Some(port.into()),
                ..Default::default()
            })
            .unwrap();
        let profile = store
            .add_profile(
                "Fake-IP lifecycle".into(),
                String::new(),
                r#"mode: rule
disallow-inbound-private: true
rules: ["MATCH,DIRECT"]
dns:
  enable: true
  enhanced-mode: fake-ip
  store-fake-ip: true
  nameserver: [127.0.0.1:9]
"#
                .into(),
                Default::default(),
                false,
                24,
            )
            .unwrap();
        let mgr = EngineManager::new(
            store.clone(),
            Arc::new(DaemonConfig::default()),
            Arc::new(PackageUidCache::new(dir.path().join("packages.list"))),
        );
        mgr.start(Some(profile.id)).await.unwrap();
        let (range, old_pool) = {
            let running = mgr.running.lock().await;
            let tunnel = &running.as_ref().unwrap().tunnel;
            assert!(tunnel.direct_policy_cell().disallow_inbound_private());
            let resolver = tunnel.resolver();
            let range = resolver.fake_ip_v4_net().unwrap();
            (range, resolver.fakeip_pool_over(range).unwrap())
        };
        old_pool.lookup("first.test").unwrap();
        let expected = old_pool.lookup("second.test").unwrap();
        assert_eq!(mgr.stop().await.runtime.state, KsuServiceState::Stopped);
        assert!(old_pool.lookup("late.test").is_none());

        // Hold the old pool across restart to prove stop flushed the file.
        mgr.start(Some(profile.id)).await.unwrap();
        let new_pool = mgr
            .running
            .lock()
            .await
            .as_ref()
            .unwrap()
            .tunnel
            .resolver()
            .fakeip_pool_over(range)
            .unwrap();
        assert_eq!(new_pool.look_back(expected).as_deref(), Some("second.test"));
        mgr.stop().await;
    }

    #[tokio::test]
    async fn post_boot_publish_conflict_restarts_previous_profile_without_overwriting_disk() {
        let _engine = ENGINE_TEST_LOCK.lock().await;
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        store
            .patch_settings(KsuSettingsPatch {
                mode: Some("system_proxy".into()),
                mixed_port: Some(port.into()),
                ..Default::default()
            })
            .unwrap();
        let add = |name: &str| {
            store
                .add_profile(
                    name.into(),
                    String::new(),
                    "mode: rule\nrules: [\"MATCH,DIRECT\"]\n".into(),
                    Default::default(),
                    false,
                    24,
                )
                .unwrap()
        };
        let a = add("A");
        let b = add("B");
        let mgr = EngineManager::new(
            store.clone(),
            Arc::new(DaemonConfig::default()),
            Arc::new(PackageUidCache::new(dir.path().join("packages.list"))),
        );
        mgr.start(Some(a.id)).await.unwrap();
        let applied = store.get_selected_profile().unwrap().unwrap().applied_yaml;
        assert!(!applied.is_empty());
        // Simulate a competing writer of B after candidate capture. The CAS
        // check runs only after the replacement listener has been started.
        store
            .update_profile_meta(b.id, "new B".into(), String::new())
            .unwrap();
        assert!(mgr.replace_running_locked(b.clone(), false).await.is_err());
        let status = mgr.status();
        assert_eq!(
            status.runtime.last_error_code.as_deref(),
            Some("profile_restored")
        );
        assert_eq!(status.runtime.state, KsuServiceState::Connected);
        assert_eq!(status.runtime.profile_id, Some(a.id));
        let reopened = Store::open(dir.path()).unwrap();
        assert_eq!(
            reopened
                .get_selected_profile()
                .unwrap()
                .unwrap()
                .applied_yaml,
            applied
        );
        assert_eq!(reopened.get_profile(b.id).unwrap().unwrap().name, "new B");
        mgr.stop().await;
    }

    #[tokio::test]
    async fn dns_scope_and_run_are_checked_even_when_stopped() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let mgr = EngineManager::new(
            store.clone(),
            Arc::new(DaemonConfig::default()),
            Arc::new(PackageUidCache::new(dir.path().join("packages.list"))),
        );
        let add = |name: &str| {
            store
                .add_profile(
                    name.into(),
                    String::new(),
                    "mode: rule".into(),
                    Default::default(),
                    false,
                    24,
                )
                .unwrap()
        };
        let a = add("A");
        let b = add("B");
        let dns = r#"{"version":1,"mode":"inherit"}"#;
        let before = store.load_dns().unwrap().settings_json;
        for (id, run) in [(a.id, "old"), (b.id, "")] {
            let result = mgr.apply_dns(dns, id, Some(run)).await;
            assert_eq!(result.outcome, "rejected");
            assert_eq!(result.issue.as_deref(), Some("PROFILE_CHANGED"));
            assert_eq!(store.load_dns().unwrap().settings_json, before);
        }
        let result = mgr.apply_dns(dns, a.id, Some("")).await;
        assert_eq!(result.outcome, "saved");
        assert!(result.issue.is_none());
        assert_eq!(store.load_dns().unwrap().settings_json, dns);
    }

    #[tokio::test]
    async fn unexpected_worker_exit_ignores_stale_run_id() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let cfg = Arc::new(DaemonConfig::default());
        let pkg = Arc::new(PackageUidCache::new(dir.path().join("packages.list")));
        let mgr = EngineManager::new(store, cfg, pkg);
        // No active handle: exit for stale run_id must be a clean no-op.
        mgr.runtime_state.write().state = KsuServiceState::Connected;
        mgr.runtime_state.write().run_id = Some("run-new".into());
        mgr.handle_unexpected_worker_exit("run-old", "late exit".into())
            .await;
        assert_eq!(mgr.runtime_state.read().state, KsuServiceState::Connected);
        assert!(mgr.runtime_state.read().last_error.is_none());
    }

    #[test]
    fn session_network_meter_splits_wifi_cellular_and_other() {
        let mut meter = SessionNetworkMeter::new(ActiveNetworkKind::Wifi);
        meter.charge(100, 200);
        assert!(meter.set_network(ActiveNetworkKind::Cellular));
        meter.charge(150, 500);
        assert!(meter.set_network(ActiveNetworkKind::Ethernet));
        meter.charge(200, 600);
        assert!(meter.set_network(ActiveNetworkKind::Other));
        meter.charge(225, 650);

        let snap = meter.snapshot(42);
        assert_eq!(snap.started_at, 42);
        assert_eq!(
            (snap.wifi_ethernet.upload, snap.wifi_ethernet.download),
            (150, 300)
        );
        assert_eq!((snap.cellular.upload, snap.cellular.download), (50, 300));
        assert_eq!((snap.other.upload, snap.other.download), (25, 50));
    }
}
