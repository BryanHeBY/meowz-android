//! Hardened SSOT storage under `/data/local/meowz/` with symlink refusal
//! (`O_NOFOLLOW`), atomic temp -> fsync -> rename -> dir fsync writes, and
//! optimistic locking for settings and configuration overrides.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{anyhow, Context, Result};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use time::OffsetDateTime;

use crate::config_patch::{ConfigurationOverride, OverrideSection, TunAddressPlan};
use crate::protocol::{
    KsuDailyTotalsDto, KsuDailyTrafficResponse, KsuDiagnosticsResponse, KsuDnsSavedResponse,
    KsuFaultEventDto, KsuProfileDto, KsuProxyMode, KsuSettingsDto, KsuSettingsPatch,
    KsuSubscriptionUserInfoDto,
};

const MAX_FILE_BYTES: u64 = 64 * 1024 * 1024;
const MAX_DIAGNOSTICS_EVENTS: usize = 200;
const DAILY_RETENTION_DAYS: i64 = 90;

pub(crate) const NETD_FWMARK_MASK: u32 = 0x000f_ffff;

/// Recovery uses the identity persisted at install time, which can predate
/// the current daemon.toml. Neither input can claim netd or RustTier state.
pub(crate) fn validate_route_identity(
    table: u32,
    priority: u32,
    intercept_mark: u32,
) -> io::Result<()> {
    // Linux reserves unspec, default, main and local. RustTier owns table
    // 250 and its rule block independently of whether RT is currently up.
    if matches!(table, 0 | 250 | 253..=255) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "route_table is reserved by Linux or RustTier",
        ));
    }
    if matches!(priority, 0 | 9498..=9500) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "route_rule_priority is reserved by Linux or RustTier",
        ));
    }
    if intercept_mark == 0 || intercept_mark & NETD_FWMARK_MASK != 0 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "intercept_mark must be non-zero and leave netd's low 20 bits clear",
        ));
    }
    Ok(())
}

static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone)]
pub struct DaemonConfig {
    pub allow_app_manage: bool,
    pub allowed_app_packages: Vec<String>,
    pub allowed_app_uids: Vec<u32>,
    pub enforce_selinux: bool,
    pub socket_path: String,
    pub firewall_backend: String,
    pub bypass_ifaces: Vec<String>,
    pub route_table: u32,
    pub route_rule_priority: u32,
    pub bypass_mark: u32,
    pub intercept_mark: u32,
}

impl Default for DaemonConfig {
    fn default() -> Self {
        Self {
            allow_app_manage: true,
            allowed_app_packages: vec!["io.github.bryanheby.meowz.ksu".into()],
            allowed_app_uids: Vec::new(),
            enforce_selinux: cfg!(target_os = "android"),
            socket_path: "/dev/meowz/meowz.sock".into(),
            firewall_backend: "auto".into(),
            bypass_ifaces: vec![
                "rt*".into(),
                "zt*".into(),
                "tun*".into(),
                "wg*".into(),
                "lxc*".into(),
                "veth*".into(),
                "br*".into(),
                "docker*".into(),
                "virbr*".into(),
                "tailscale*".into(),
                "rmnet_ims*".into(),
            ],
            route_table: 251,
            route_rule_priority: 9600,
            bypass_mark: 0x0010_0000,
            intercept_mark: 0x0020_0000,
        }
    }
}

impl DaemonConfig {
    pub fn load(path: &Path) -> Result<Self> {
        let mut cfg = Self::default();
        if let Some(raw) = read_optional_text(path)? {
            cfg.parse_toml(&raw)?;
        }
        cfg.validate()?;
        Ok(cfg)
    }

    pub fn parse_toml(&mut self, raw: &str) -> Result<()> {
        for (idx, raw_line) in raw.lines().enumerate() {
            let line = strip_toml_comment(raw_line).trim();
            if line.is_empty() || line.starts_with('[') {
                continue;
            }
            let (key, value) = line
                .split_once('=')
                .ok_or_else(|| anyhow!("daemon.toml:{}: expected key = value", idx + 1))?;
            let key = key.trim();
            let value = value.trim();
            match key {
                "allow_app_manage" => self.allow_app_manage = parse_toml_bool(value, key)?,
                "enforce_selinux" => self.enforce_selinux = parse_toml_bool(value, key)?,
                "allowed_app_packages" => {
                    self.allowed_app_packages = parse_toml_string_array(value, key)?;
                }
                "allowed_app_uids" => {
                    self.allowed_app_uids = parse_toml_u32_array(value, key)?;
                }
                "socket_path" => self.socket_path = parse_toml_string(value, key)?,
                "firewall_backend" => self.firewall_backend = parse_toml_string(value, key)?,
                "bypass_ifaces" => self.bypass_ifaces = parse_toml_string_array(value, key)?,
                "route_table" => self.route_table = parse_toml_u32(value, key)?,
                "route_rule_priority" => self.route_rule_priority = parse_toml_u32(value, key)?,
                "bypass_mark" => self.bypass_mark = parse_toml_u32(value, key)?,
                "intercept_mark" => self.intercept_mark = parse_toml_u32(value, key)?,
                _ => {
                    tracing::warn!("daemon.toml:{}: ignoring unknown key '{}'", idx + 1, key);
                }
            }
        }
        Ok(())
    }

    pub fn validate(&self) -> Result<()> {
        if self.socket_path.trim().is_empty() || !self.socket_path.starts_with('/') {
            anyhow::bail!("daemon.toml: socket_path must be an absolute path");
        }
        validate_route_identity(
            self.route_table,
            self.route_rule_priority,
            self.intercept_mark,
        )
        .map_err(|err| anyhow!("daemon.toml: {err}"))?;
        if self.bypass_mark == 0 || self.bypass_mark & NETD_FWMARK_MASK != 0 {
            anyhow::bail!(
                "daemon.toml: bypass_mark must be non-zero and leave netd's low 20 bits clear"
            );
        }
        if (self.bypass_mark & self.intercept_mark) != 0 {
            anyhow::bail!("daemon.toml: bypass_mark and intercept_mark must be disjoint");
        }
        // Match the core's TproxyFirewallPlan grammar here too: TUN renders
        // these tokens directly into iptables-restore, without a TPROXY plan.
        for (index, pattern) in self.bypass_ifaces.iter().enumerate() {
            let stem = pattern.strip_suffix(['*', '+']).unwrap_or(pattern);
            if pattern.len() > 15
                || stem.is_empty()
                || !stem
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-.".contains(&b))
            {
                anyhow::bail!("daemon.toml: invalid bypass_ifaces[{index}] pattern");
            }
        }
        match self.firewall_backend.as_str() {
            "auto" | "nft_first" | "iptables_first" | "iptables" | "nftables" => {}
            other => anyhow::bail!("daemon.toml: invalid firewall_backend '{other}'"),
        }
        Ok(())
    }
}

fn strip_toml_comment(line: &str) -> &str {
    let mut in_quotes = false;
    let mut escaped = false;
    for (idx, ch) in line.char_indices() {
        if in_quotes {
            if escaped {
                escaped = false;
            } else if ch == '\\' {
                escaped = true;
            } else if ch == '"' {
                in_quotes = false;
            }
        } else if ch == '"' {
            in_quotes = true;
        } else if ch == '#' {
            return &line[..idx];
        }
    }
    line
}

fn parse_toml_bool(v: &str, key: &str) -> Result<bool> {
    match v {
        "true" => Ok(true),
        "false" => Ok(false),
        _ => anyhow::bail!("daemon.toml: invalid boolean for {key}: {v}"),
    }
}

fn parse_toml_u32(v: &str, key: &str) -> Result<u32> {
    let cleaned = v.replace('_', "");
    if let Some(hex) = cleaned
        .strip_prefix("0x")
        .or_else(|| cleaned.strip_prefix("0X"))
    {
        u32::from_str_radix(hex, 16)
            .with_context(|| format!("daemon.toml: invalid hex u32 for {key}: {v}"))
    } else {
        cleaned
            .parse::<u32>()
            .with_context(|| format!("daemon.toml: invalid u32 for {key}: {v}"))
    }
}

fn parse_toml_string(v: &str, key: &str) -> Result<String> {
    serde_json::from_str::<String>(v)
        .with_context(|| format!("daemon.toml: invalid string for {key}: {v}"))
}

fn parse_toml_string_array(v: &str, key: &str) -> Result<Vec<String>> {
    serde_json::from_str::<Vec<String>>(v)
        .with_context(|| format!("daemon.toml: invalid string array for {key}: {v}"))
}

fn parse_toml_u32_array(v: &str, key: &str) -> Result<Vec<u32>> {
    let inner = v
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .ok_or_else(|| anyhow!("daemon.toml: expected array for {key}: {v}"))?
        .trim();
    if inner.is_empty() {
        return Ok(Vec::new());
    }
    inner
        .split(',')
        .map(|item| parse_toml_u32(item.trim(), key))
        .collect()
}

#[derive(Debug)]
pub enum StoreError {
    RevisionConflict {
        expected: u64,
        current: u64,
        message: String,
    },
    NotFound(String),
    InvalidInput(String),
    Io(anyhow::Error),
}

impl std::fmt::Display for StoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::RevisionConflict { message, .. }
            | Self::NotFound(message)
            | Self::InvalidInput(message) => f.write_str(message),
            Self::Io(err) => write!(f, "{err:#}"),
        }
    }
}

impl std::error::Error for StoreError {}

impl From<anyhow::Error> for StoreError {
    fn from(value: anyhow::Error) -> Self {
        Self::Io(value)
    }
}

impl From<io::Error> for StoreError {
    fn from(value: io::Error) -> Self {
        Self::Io(value.into())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StoredSettings {
    pub revision: u64,
    pub settings: KsuSettingsDto,
}

impl Default for StoredSettings {
    fn default() -> Self {
        Self {
            revision: 1,
            settings: KsuSettingsDto::default(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfileMeta {
    id: i64,
    #[serde(default)]
    document: Option<uuid::Uuid>,
    name: String,
    url: String,
    selected: bool,
    last_updated: i64,
    tx: u64,
    rx: u64,
    selected_proxy: String,
    #[serde(default)]
    user_info: KsuSubscriptionUserInfoDto,
    #[serde(default = "default_true")]
    auto_update: bool,
    #[serde(default = "default_interval_hours")]
    update_interval_hours: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfileDocument {
    yaml_content: String,
    yaml_backup: String,
    applied_yaml: String,
}

const fn default_true() -> bool {
    true
}

const fn default_interval_hours() -> u32 {
    24
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfilesIndex {
    next_id: i64,
    profiles: Vec<ProfileMeta>,
}

impl ProfilesIndex {
    fn ensure_next_id(&mut self) {
        let max_existing = self.profiles.iter().map(|p| p.id).max().unwrap_or(0);
        if self.next_id <= max_existing {
            self.next_id = max_existing + 1;
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DailyTrafficStore {
    days: BTreeMap<String, KsuDailyTotalsDto>,
    // Commit these IDs in the same atomic write as their bytes. If stopping
    // between the rename and removing the pending file, replay is harmless.
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    recovered_runs: BTreeSet<String>,
}

#[derive(Serialize, Deserialize)]
struct PendingDailyDelta {
    day: String,
    tx: u64,
    rx: u64,
}

pub struct Store {
    data_dir: PathBuf,
    home_dir: PathBuf,
    lock: Mutex<()>,
}

impl Store {
    pub fn open(data_dir: impl AsRef<Path>) -> Result<Self> {
        let data_dir = data_dir.as_ref().to_path_buf();
        ensure_private_dir(&data_dir)?;
        for sub in [
            "config",
            "state",
            "state/overrides",
            "state/overrides/profiles",
            "profiles",
            "home",
            "logs",
        ] {
            ensure_private_dir(&data_dir.join(sub))?;
        }
        let home_dir = data_dir.join("home");
        Ok(Self {
            data_dir,
            home_dir,
            lock: Mutex::new(()),
        })
    }

    pub fn data_dir(&self) -> &Path {
        &self.data_dir
    }

    pub fn home_dir(&self) -> &Path {
        &self.home_dir
    }

    pub fn config_path(&self) -> PathBuf {
        self.data_dir.join("config/daemon.toml")
    }

    fn settings_path(&self) -> PathBuf {
        self.data_dir.join("state/settings.json")
    }

    fn profiles_index_path(&self) -> PathBuf {
        self.data_dir.join("state/profiles.json")
    }

    fn profile_yaml_path(&self, id: i64) -> PathBuf {
        self.data_dir.join(format!("profiles/{id}.yaml"))
    }

    fn profile_backup_path(&self, id: i64) -> PathBuf {
        self.data_dir.join(format!("profiles/{id}.backup.yaml"))
    }

    fn profile_applied_path(&self, id: i64) -> PathBuf {
        self.data_dir.join(format!("profiles/{id}.applied.yaml"))
    }

    fn override_path(&self, profile_id: Option<i64>) -> PathBuf {
        match profile_id {
            None => self.data_dir.join("state/overrides/global.json"),
            Some(id) => self
                .data_dir
                .join(format!("state/overrides/profiles/{id}.json")),
        }
    }

    fn dns_path(&self) -> PathBuf {
        self.data_dir.join("state/dns.json")
    }

    fn daily_traffic_path(&self) -> PathBuf {
        self.data_dir.join("state/daily_traffic.json")
    }

    fn pending_daily_path(&self) -> PathBuf {
        self.data_dir.join("state/daily_pending.json")
    }

    fn diagnostics_path(&self) -> PathBuf {
        self.data_dir.join("state/diagnostics.json")
    }

    // -------------------------------------------------------------------------
    // Settings (optimistic lock)
    // -------------------------------------------------------------------------

    pub fn load_settings(&self) -> Result<StoredSettings> {
        let _guard = self.lock.lock();
        self.load_settings_unlocked()
    }

    fn load_settings_unlocked(&self) -> Result<StoredSettings> {
        let path = self.settings_path();
        let Some(text) = read_optional_text(&path)? else {
            return Ok(StoredSettings::default());
        };
        let mut stored: StoredSettings =
            serde_json::from_str(&text).context("parse state/settings.json")?;
        if stored.revision == 0 {
            stored.revision = 1;
        }
        Ok(stored)
    }

    /// Restore a rejected transaction only if no newer writer has won.
    /// Advance the revision even on rollback so stale screens must re-read.
    pub(crate) fn revert_settings(
        &self,
        revision: u64,
        previous: KsuSettingsDto,
    ) -> Result<(), StoreError> {
        let _guard = self.lock.lock();
        let mut current = self.load_settings_unlocked()?;
        if current.revision != revision {
            return Err(StoreError::RevisionConflict {
                expected: revision,
                current: current.revision,
                message: "Settings changed during rollback".into(),
            });
        }
        current.revision += 1;
        current.settings = previous;
        write_json_atomic(&self.settings_path(), &current)?;
        Ok(())
    }

    pub fn patch_settings(
        &self,
        patch: KsuSettingsPatch,
    ) -> Result<(StoredSettings, KsuSettingsDto), StoreError> {
        let _guard = self.lock.lock();
        let mut stored = self.load_settings_unlocked()?;
        if let Some(expected) = patch.expected_revision {
            if expected != stored.revision {
                return Err(StoreError::RevisionConflict {
                    expected,
                    current: stored.revision,
                    message: format!(
                        "Settings revision conflict: expected {expected}, current {}",
                        stored.revision
                    ),
                });
            }
        }
        let previous = stored.settings.clone();
        let mut next = stored.settings.clone();

        if let Some(mode_wire) = patch.mode {
            next.mode = KsuProxyMode::parse_wire(&mode_wire).ok_or_else(|| {
                StoreError::InvalidInput(format!("Unknown proxy mode: {mode_wire}"))
            })?;
        }
        if let Some(auto_set) = patch.system_proxy_auto_set {
            next.system_proxy_auto_set = auto_set;
        }
        if let Some(port) = patch.mixed_port {
            if !(1..=65535).contains(&port) {
                return Err(StoreError::InvalidInput(format!(
                    "mixedPort must be between 1 and 65535 (got {port})"
                )));
            }
            next.mixed_port = port as u16;
        }
        if let Some(port) = patch.tproxy_port {
            if !(1..=65535).contains(&port) {
                return Err(StoreError::InvalidInput(format!(
                    "tproxyPort must be between 1 and 65535 (got {port})"
                )));
            }
            next.tproxy_port = port as u16;
        }
        if next.mixed_port == next.tproxy_port {
            return Err(StoreError::InvalidInput(
                "mixedPort and tproxyPort must be distinct".into(),
            ));
        }
        // Never interpret a bare legacy toggle as permission to expose all
        // interfaces. The new wire key is ignored by an old daemon, so a
        // concurrent downgrade cannot open a wildcard listener either.
        let lan_patch = patch.explicit_enabled.is_some() || patch.lan_interfaces.is_some();
        let forward_patch = patch.forward_enabled.is_some() || patch.forward_interfaces.is_some();
        if (lan_patch || forward_patch) && patch.expected_revision.is_none() {
            return Err(StoreError::InvalidInput(
                "LAN changes require expectedRevision".into(),
            ));
        }
        if patch.allow_lan == Some(true) || (patch.allow_lan.is_some() && lan_patch) {
            return Err(StoreError::InvalidInput(
                "Select explicit proxy interfaces".into(),
            ));
        }
        if let Some(on) = patch.explicit_enabled.or(patch.allow_lan) {
            next.allow_lan = on;
        }
        if let Some(on) = patch.forward_enabled {
            next.forward_enabled = on;
        }
        if let Some(list) = patch.lan_interfaces {
            next.lan_interfaces = list;
        }
        if let Some(list) = patch.forward_interfaces {
            next.forward_interfaces = list;
        }
        for list in [&mut next.lan_interfaces, &mut next.forward_interfaces] {
            crate::lan::validate(list).map_err(|e| StoreError::InvalidInput(e.into()))?;
        }
        if (lan_patch && next.allow_lan && next.lan_interfaces.is_empty())
            || (forward_patch && next.forward_enabled && next.forward_interfaces.is_empty())
        {
            return Err(StoreError::InvalidInput(
                "Select at least one interface".into(),
            ));
        }
        if forward_patch && next.forward_enabled && next.mode != KsuProxyMode::Tproxy {
            return Err(StoreError::InvalidInput(
                "Forwarded traffic requires TPROXY".into(),
            ));
        }
        if patch.next_route_mode.is_some()
            && (patch.expected_revision.is_none()
                || patch.clear_route_mode.is_some()
                || patch.route_mode.is_some())
        {
            return Err(StoreError::InvalidInput(
                "nextRouteMode requires expectedRevision and no live route patch".into(),
            ));
        }
        if patch.clear_route_mode == Some(true) || patch.next_route_mode.as_deref() == Some("") {
            next.route_mode = None;
        } else if let Some(route_mode) = patch.next_route_mode.or(patch.route_mode) {
            let normalized = route_mode.trim().to_ascii_lowercase();
            match normalized.as_str() {
                "rule" | "global" | "direct" => next.route_mode = Some(normalized),
                _ => {
                    return Err(StoreError::InvalidInput(format!(
                        "Invalid routeMode: {route_mode}"
                    )));
                }
            }
        }
        if let Some(per_app) = patch.per_app {
            let mode = per_app.mode.trim().to_ascii_lowercase();
            if mode != "proxy" && mode != "bypass" {
                return Err(StoreError::InvalidInput(format!(
                    "Invalid perApp.mode: {}",
                    per_app.mode
                )));
            }
            let mut pkgs = per_app.packages;
            if pkgs
                .iter()
                .any(|pkg| pkg.is_empty() || pkg.chars().any(char::is_whitespace))
            {
                return Err(StoreError::InvalidInput("Invalid perApp package".into()));
            }
            pkgs.sort();
            pkgs.dedup();
            next.per_app = crate::protocol::KsuPerAppDto {
                mode,
                packages: pkgs,
            };
        }
        if let Some(plan) = patch.tun_address_plan {
            TunAddressPlan::parse(&plan.ipv4_subnet, &plan.ipv6_subnet)
                .map_err(|e| StoreError::InvalidInput(format!("Invalid tunAddressPlan: {e}")))?;
            next.tun_address_plan = Some(plan);
        }
        if let Some(start_on_boot) = patch.start_on_boot {
            next.start_on_boot = start_on_boot;
        }

        stored.revision += 1;
        stored.settings = next;
        write_json_atomic(&self.settings_path(), &stored)?;
        Ok((stored, previous))
    }

    // -------------------------------------------------------------------------
    // Profiles
    // -------------------------------------------------------------------------

    fn load_profiles_index_unlocked(&self) -> Result<ProfilesIndex> {
        let path = self.profiles_index_path();
        let Some(text) = read_optional_text(&path)? else {
            return Ok(ProfilesIndex {
                next_id: 1,
                profiles: Vec::new(),
            });
        };
        let mut idx: ProfilesIndex =
            serde_json::from_str(&text).context("parse state/profiles.json")?;
        idx.ensure_next_id();
        Ok(idx)
    }

    fn save_profiles_index_unlocked(&self, idx: &ProfilesIndex) -> Result<()> {
        write_json_atomic(&self.profiles_index_path(), idx)
    }

    fn document_path(&self, id: i64, version: uuid::Uuid) -> PathBuf {
        self.data_dir.join(format!("profiles/{id}.{version}.json"))
    }

    fn hydrate_profile_unlocked(&self, meta: &ProfileMeta) -> Result<KsuProfileDto> {
        let ProfileDocument {
            yaml_content,
            yaml_backup,
            applied_yaml,
        } = match meta.document {
            Some(version) => {
                let raw = read_text_nofollow(&self.document_path(meta.id, version))?;
                serde_json::from_str(&raw).context("parse profile document")?
            }
            None => ProfileDocument {
                yaml_content: read_text_nofollow(&self.profile_yaml_path(meta.id))?,
                yaml_backup: read_optional_text(&self.profile_backup_path(meta.id))?
                    .unwrap_or_default(),
                applied_yaml: read_optional_text(&self.profile_applied_path(meta.id))?
                    .unwrap_or_default(),
            },
        };
        Ok(KsuProfileDto {
            id: meta.id,
            name: meta.name.clone(),
            url: meta.url.clone(),
            yaml_content,
            selected: meta.selected,
            last_updated: meta.last_updated,
            tx: meta.tx,
            rx: meta.rx,
            selected_proxy: meta.selected_proxy.clone(),
            yaml_backup,
            user_info: meta.user_info.clone(),
            auto_update: meta.auto_update,
            update_interval_hours: meta.update_interval_hours,
            applied_yaml,
        })
    }

    pub fn list_profiles(&self) -> Result<Vec<KsuProfileDto>> {
        let _guard = self.lock.lock();
        let idx = self.load_profiles_index_unlocked()?;
        idx.profiles
            .iter()
            .map(|m| self.hydrate_profile_unlocked(m))
            .collect()
    }

    pub fn get_profile(&self, id: i64) -> Result<Option<KsuProfileDto>> {
        let _guard = self.lock.lock();
        let idx = self.load_profiles_index_unlocked()?;
        idx.profiles
            .iter()
            .find(|m| m.id == id)
            .map(|m| self.hydrate_profile_unlocked(m))
            .transpose()
    }

    pub fn get_selected_profile(&self) -> Result<Option<KsuProfileDto>> {
        let _guard = self.lock.lock();
        let idx = self.load_profiles_index_unlocked()?;
        idx.profiles
            .iter()
            .find(|m| m.selected)
            .or_else(|| idx.profiles.first())
            .map(|m| self.hydrate_profile_unlocked(m))
            .transpose()
    }

    pub fn add_profile(
        &self,
        name: String,
        url: String,
        yaml_content: String,
        user_info: KsuSubscriptionUserInfoDto,
        auto_update: bool,
        update_interval_hours: u32,
    ) -> Result<KsuProfileDto, StoreError> {
        let name = name.trim().to_owned();
        if name.is_empty() {
            return Err(StoreError::InvalidInput(
                "Profile name must not be empty".into(),
            ));
        }
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        idx.ensure_next_id();
        let id = idx.next_id;
        idx.next_id += 1;
        let selected = idx.profiles.is_empty();
        write_text_atomic(&self.profile_yaml_path(id), &yaml_content)?;
        let meta = ProfileMeta {
            document: None,
            id,
            name,
            url,
            selected,
            last_updated: now_millis(),
            tx: 0,
            rx: 0,
            selected_proxy: String::new(),
            user_info,
            auto_update,
            update_interval_hours: update_interval_hours.max(1),
        };
        let dto = self.hydrate_profile_unlocked(&meta)?;
        idx.profiles.push(meta);
        self.save_profiles_index_unlocked(&idx)?;
        Ok(dto)
    }

    pub fn update_profile_meta(
        &self,
        id: i64,
        name: String,
        url: String,
    ) -> Result<KsuProfileDto, StoreError> {
        let name = name.trim().to_owned();
        if name.is_empty() {
            return Err(StoreError::InvalidInput(
                "Profile name must not be empty".into(),
            ));
        }
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let meta = idx
            .profiles
            .iter_mut()
            .find(|m| m.id == id)
            .ok_or_else(|| StoreError::NotFound(format!("Profile {id} not found")))?;
        meta.name = name;
        meta.url = url;
        meta.last_updated = now_millis().max(meta.last_updated.saturating_add(1));
        let dto = self.hydrate_profile_unlocked(meta)?;
        self.save_profiles_index_unlocked(&idx)?;
        Ok(dto)
    }

    pub fn set_profile_auto_update(
        &self,
        id: i64,
        enabled: bool,
        interval_hours: u32,
    ) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let meta = idx
            .profiles
            .iter_mut()
            .find(|m| m.id == id)
            .ok_or_else(|| StoreError::NotFound(format!("Profile {id} not found")))?;
        meta.auto_update = enabled;
        meta.update_interval_hours = interval_hours.max(1);
        let dto = self.hydrate_profile_unlocked(meta)?;
        self.save_profiles_index_unlocked(&idx)?;
        Ok(dto)
    }

    pub fn select_profile(&self, id: i64) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        if !idx.profiles.iter().any(|m| m.id == id) {
            return Err(StoreError::NotFound(format!("Profile {id} not found")));
        }
        let mut selected_dto = None;
        for meta in &mut idx.profiles {
            meta.selected = meta.id == id;
            if meta.selected {
                selected_dto = Some(self.hydrate_profile_unlocked(meta)?);
            }
        }
        self.save_profiles_index_unlocked(&idx)?;
        Ok(selected_dto.expect("matched profile exists"))
    }

    pub fn duplicate_profile(
        &self,
        id: i64,
        name: String,
    ) -> Result<Option<KsuProfileDto>, StoreError> {
        let name = name.trim().to_owned();
        if name.is_empty() {
            return Err(StoreError::InvalidInput(
                "Profile name must not be empty".into(),
            ));
        }
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let Some(src) = idx.profiles.iter().find(|m| m.id == id).cloned() else {
            return Ok(None);
        };
        let src_yaml = self.hydrate_profile_unlocked(&src)?.yaml_content;
        idx.ensure_next_id();
        let new_id = idx.next_id;
        idx.next_id += 1;
        write_text_atomic(&self.profile_yaml_path(new_id), &src_yaml)?;
        let meta = ProfileMeta {
            document: None,
            id: new_id,
            name,
            url: src.url,
            selected: false,
            last_updated: now_millis(),
            tx: 0,
            rx: 0,
            selected_proxy: src.selected_proxy,
            user_info: src.user_info,
            auto_update: src.auto_update,
            update_interval_hours: src.update_interval_hours,
        };
        let dto = self.hydrate_profile_unlocked(&meta)?;
        idx.profiles.push(meta);
        self.save_profiles_index_unlocked(&idx)?;
        Ok(Some(dto))
    }

    /// Publish content, backup, effective YAML, metadata and selection with
    /// a single index rename. Failed writes cannot alter the previous version.
    pub fn publish_profile(
        &self,
        candidate: &KsuProfileDto,
        select: bool,
        changed: bool,
    ) -> Result<KsuProfileDto, StoreError> {
        self.publish_profile_with(candidate, select, changed, |idx| {
            self.save_profiles_index_unlocked(idx)
        })
    }

    fn publish_profile_with(
        &self,
        candidate: &KsuProfileDto,
        select: bool,
        changed: bool,
        commit: impl FnOnce(&ProfilesIndex) -> Result<()>,
    ) -> Result<KsuProfileDto, StoreError> {
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let id = candidate.id;
        if select {
            for meta in &mut idx.profiles {
                meta.selected = meta.id == id;
            }
        }
        let meta = idx
            .profiles
            .iter_mut()
            .find(|m| m.id == id)
            .ok_or_else(|| StoreError::NotFound(format!("Profile {id} not found")))?;
        if meta.url != candidate.url || meta.last_updated != candidate.last_updated {
            return Err(StoreError::RevisionConflict {
                expected: candidate.last_updated as u64,
                current: meta.last_updated as u64,
                message: "Profile changed while preparing candidate".into(),
            });
        }
        let old_document = meta.document;
        let version = uuid::Uuid::new_v4();
        let path = self.document_path(id, version);
        let doc = ProfileDocument {
            yaml_content: candidate.yaml_content.clone(),
            yaml_backup: candidate.yaml_backup.clone(),
            applied_yaml: candidate.applied_yaml.clone(),
        };
        write_json_atomic(&path, &doc)?;
        meta.document = Some(version);
        if changed {
            meta.last_updated = now_millis().max(meta.last_updated.saturating_add(1));
            meta.user_info = candidate.user_info.clone();
        }
        let dto = self.hydrate_profile_unlocked(meta)?;
        if let Err(err) = commit(&idx) {
            let _ = fs::remove_file(path);
            return Err(err.into());
        }
        // Only obsolete content is removed, never the last indexed document.
        if let Some(old) = old_document {
            let _ = fs::remove_file(self.document_path(id, old));
        } else {
            for old in [
                self.profile_yaml_path(id),
                self.profile_backup_path(id),
                self.profile_applied_path(id),
            ] {
                let _ = fs::remove_file(old);
            }
        }
        Ok(dto)
    }

    pub fn prepare_refresh(
        &self,
        expected: &KsuProfileDto,
        yaml: &str,
        user_info: Option<KsuSubscriptionUserInfoDto>,
        only_if_unedited: bool,
    ) -> Result<(String, Option<KsuProfileDto>), StoreError> {
        if yaml.trim().is_empty() {
            return Err(StoreError::InvalidInput(
                "Subscription payload must not be empty".into(),
            ));
        }
        let Some(mut profile) = self.get_profile(expected.id)? else {
            return Ok(("Removed".into(), None));
        };
        if only_if_unedited && (!profile.auto_update || !profile.yaml_backup.is_empty()) {
            return Ok(("Skipped".into(), Some(profile)));
        }
        if profile.url != expected.url
            || profile.last_updated != expected.last_updated
            || profile.yaml_content != expected.yaml_content
        {
            return Ok(("Superseded".into(), Some(profile)));
        }
        profile.yaml_content = yaml.to_owned();
        profile.yaml_backup.clear();
        if let Some(info) = user_info {
            profile.user_info = info;
        }
        Ok(("Updated".into(), Some(profile)))
    }

    pub fn edited_candidate(
        &self,
        id: i64,
        yaml: Option<&str>,
        expected: &crate::protocol::KsuExpectedProfile,
    ) -> Result<KsuProfileDto, StoreError> {
        let mut profile = self
            .get_profile(id)?
            .ok_or_else(|| StoreError::NotFound(format!("Profile {id} not found")))?;
        if expected
            .expected_url
            .as_ref()
            .is_some_and(|url| *url != profile.url)
            || expected
                .expected_yaml
                .as_ref()
                .is_some_and(|yaml| *yaml != profile.yaml_content)
            || expected
                .expected_last_updated
                .is_some_and(|rev| rev != profile.last_updated)
        {
            return Err(StoreError::RevisionConflict {
                expected: expected.expected_last_updated.unwrap_or_default() as u64,
                current: profile.last_updated as u64,
                message: "Profile changed since it was opened".into(),
            });
        }
        if let Some(yaml) = yaml {
            if profile.yaml_backup.is_empty() {
                profile.yaml_backup = profile.yaml_content.clone();
            }
            profile.yaml_content = yaml.to_owned();
        } else if !profile.yaml_backup.is_empty() {
            profile.yaml_content = std::mem::take(&mut profile.yaml_backup);
        } else {
            return Err(StoreError::InvalidInput(
                "Profile backup unavailable".into(),
            ));
        }
        Ok(profile)
    }

    pub fn save_selected_proxy(&self, id: i64, proxy_name: String) -> Result<(), StoreError> {
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let meta = idx
            .profiles
            .iter_mut()
            .find(|m| m.id == id)
            .ok_or_else(|| StoreError::NotFound(format!("Profile {id} not found")))?;
        meta.selected_proxy = proxy_name;
        self.save_profiles_index_unlocked(&idx)?;
        Ok(())
    }

    pub fn delete_profile(&self, id: i64) -> Result<(), StoreError> {
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        let document = idx
            .profiles
            .iter()
            .find(|p| p.id == id)
            .and_then(|p| p.document);
        let before = idx.profiles.len();
        idx.profiles.retain(|m| m.id != id);
        if idx.profiles.len() == before {
            return Err(StoreError::NotFound(format!("Profile {id} not found")));
        }
        if !idx.profiles.iter().any(|m| m.selected) {
            if let Some(first) = idx.profiles.first_mut() {
                first.selected = true;
            }
        }
        self.save_profiles_index_unlocked(&idx)?;
        if let Some(version) = document {
            let _ = fs::remove_file(self.document_path(id, version));
        }
        let _ = fs::remove_file(self.profile_yaml_path(id));
        let _ = fs::remove_file(self.profile_backup_path(id));
        let _ = fs::remove_file(self.profile_applied_path(id));
        let _ = fs::remove_file(self.override_path(Some(id)));
        Ok(())
    }

    pub fn add_profile_traffic(&self, id: i64, tx_delta: u64, rx_delta: u64) -> Result<()> {
        if tx_delta == 0 && rx_delta == 0 {
            return Ok(());
        }
        let _guard = self.lock.lock();
        let mut idx = self.load_profiles_index_unlocked()?;
        if let Some(meta) = idx.profiles.iter_mut().find(|m| m.id == id) {
            meta.tx = meta.tx.saturating_add(tx_delta);
            meta.rx = meta.rx.saturating_add(rx_delta);
            self.save_profiles_index_unlocked(&idx)?;
        }
        Ok(())
    }

    // -------------------------------------------------------------------------
    // Overrides (optimistic section lock)
    // -------------------------------------------------------------------------

    pub fn load_override_json(&self, profile_id: Option<i64>) -> Result<Option<String>> {
        let _guard = self.lock.lock();
        let path = self.override_path(profile_id);
        if !path.exists() {
            return Ok(None);
        }
        Ok(Some(read_text_nofollow(&path)?))
    }

    pub fn load_override(&self, profile_id: Option<i64>) -> Result<ConfigurationOverride> {
        let raw = self.load_override_json(profile_id)?;
        match raw.as_deref() {
            None | Some("") => Ok(ConfigurationOverride::default()),
            Some(text) => ConfigurationOverride::decode(text),
        }
    }

    pub fn save_override_section(
        &self,
        profile_id: Option<i64>,
        section: OverrideSection,
        expected_json: &str,
        candidate_json: &str,
    ) -> Result<String, StoreError> {
        let expected = if expected_json.trim().is_empty() {
            ConfigurationOverride::default()
        } else {
            ConfigurationOverride::decode(expected_json)
                .map_err(|e| StoreError::InvalidInput(format!("Invalid expected override: {e}")))?
        };
        let candidate = if candidate_json.trim().is_empty() {
            ConfigurationOverride::default()
        } else {
            ConfigurationOverride::decode(candidate_json)
                .map_err(|e| StoreError::InvalidInput(format!("Invalid candidate override: {e}")))?
        };

        let _guard = self.lock.lock();
        let path = self.override_path(profile_id);
        let current = if path.exists() {
            let text = read_text_nofollow(&path)?;
            if text.trim().is_empty() {
                ConfigurationOverride::default()
            } else {
                ConfigurationOverride::decode(&text)?
            }
        } else {
            ConfigurationOverride::default()
        };

        if !section.matches(&current, &expected) {
            return Err(StoreError::RevisionConflict {
                expected: 0,
                current: 0,
                message: format!("Override section {section:?} was modified concurrently"),
            });
        }
        let merged = section.patch(&current, &candidate);
        let encoded = merged
            .encode()
            .map_err(|e| StoreError::InvalidInput(format!("Cannot encode override: {e}")))?;
        write_text_atomic(&path, &encoded)?;
        Ok(encoded)
    }

    // -------------------------------------------------------------------------
    // DNS settings
    // -------------------------------------------------------------------------

    pub fn load_dns(&self) -> Result<KsuDnsSavedResponse> {
        let _guard = self.lock.lock();
        let path = self.dns_path();
        if !path.exists() {
            return Ok(KsuDnsSavedResponse::default());
        }
        let text = read_text_nofollow(&path)?;
        Ok(serde_json::from_str(&text).unwrap_or(KsuDnsSavedResponse {
            settings_json: String::new(),
            invalid: true,
        }))
    }

    pub fn save_dns(&self, settings_json: String, invalid: bool) -> Result<()> {
        let _guard = self.lock.lock();
        let payload = KsuDnsSavedResponse {
            settings_json,
            invalid,
        };
        write_json_atomic(&self.dns_path(), &payload)
    }

    // -------------------------------------------------------------------------
    // Daily traffic history
    // -------------------------------------------------------------------------

    pub fn add_daily_traffic(&self, tx_delta: u64, rx_delta: u64) -> Result<()> {
        self.add_daily_traffic_at(
            tx_delta,
            rx_delta,
            now_unix_secs(),
            crate::android_net::detect_local_time_zone(),
        )
    }

    pub fn add_daily_traffic_at(
        &self,
        tx_delta: u64,
        rx_delta: u64,
        unix_secs: i64,
        tz: meowz_common::traffic_ledger::TimeZone,
    ) -> Result<()> {
        if tx_delta == 0 && rx_delta == 0 {
            return Ok(());
        }
        let _guard = self.lock.lock();
        let mut store = self.load_daily_traffic_unlocked()?;
        let now = crate::android_net::local_date_for_unix(unix_secs, tz);
        let key = format!(
            "{:04}-{:02}-{:02}",
            now.year(),
            u8::from(now.month()),
            now.day()
        );
        let entry = store.days.entry(key).or_default();
        entry.tx = entry.tx.saturating_add(tx_delta);
        entry.rx = entry.rx.saturating_add(rx_delta);
        let cutoff = now - time::Duration::days(DAILY_RETENTION_DAYS);
        let cutoff_key = format!(
            "{:04}-{:02}-{:02}",
            cutoff.year(),
            u8::from(cutoff.month()),
            cutoff.day()
        );
        store
            .days
            .retain(|day, _| day.as_str() >= cutoff_key.as_str());
        write_json_atomic(&self.daily_traffic_path(), &store)
    }

    pub fn read_daily_traffic(&self) -> Result<KsuDailyTrafficResponse> {
        self.read_daily_traffic_at(
            now_unix_secs(),
            crate::android_net::detect_local_time_zone(),
        )
    }

    pub fn read_daily_traffic_at(
        &self,
        unix_secs: i64,
        tz: meowz_common::traffic_ledger::TimeZone,
    ) -> Result<KsuDailyTrafficResponse> {
        let _guard = self.lock.lock();
        let store = self.load_daily_traffic_unlocked()?;
        let now = crate::android_net::local_date_for_unix(unix_secs, tz);
        let today_key = format!(
            "{:04}-{:02}-{:02}",
            now.year(),
            u8::from(now.month()),
            now.day()
        );
        let month_prefix = format!("{:04}-{:02}-", now.year(), u8::from(now.month()));
        let today = store.days.get(&today_key).cloned().unwrap_or_default();
        let mut this_month = KsuDailyTotalsDto::default();
        for (day, totals) in &store.days {
            if day.starts_with(&month_prefix) {
                this_month.tx = this_month.tx.saturating_add(totals.tx);
                this_month.rx = this_month.rx.saturating_add(totals.rx);
            }
        }
        Ok(KsuDailyTrafficResponse { today, this_month })
    }

    /// Called after the last sampler has exited, if the normal flush failed.
    /// Preserve the original accounting day even when recovery is much later.
    pub(crate) fn defer_final_daily_delta(
        &self,
        run_id: &str,
        tx: u64,
        rx: u64,
        unix_secs: i64,
        tz: meowz_common::traffic_ledger::TimeZone,
    ) -> Result<()> {
        if tx == 0 && rx == 0 {
            return Ok(());
        }
        let _guard = self.lock.lock();
        let mut pending = self.load_pending_daily_unlocked()?;
        let day = crate::android_net::local_date_for_unix(unix_secs, tz).to_string();
        pending.insert(run_id.into(), PendingDailyDelta { day, tx, rx });
        write_json_atomic(&self.pending_daily_path(), &pending)
    }

    fn load_pending_daily_unlocked(&self) -> Result<BTreeMap<String, PendingDailyDelta>> {
        match read_optional_text(&self.pending_daily_path())? {
            None => Ok(BTreeMap::new()),
            Some(text) => serde_json::from_str(&text).context("parse state/daily_pending.json"),
        }
    }

    fn load_daily_traffic_unlocked(&self) -> Result<DailyTrafficStore> {
        let mut store: DailyTrafficStore = match read_optional_text(&self.daily_traffic_path())? {
            None => DailyTrafficStore::default(),
            Some(text) => serde_json::from_str(&text).context("parse state/daily_traffic.json")?,
        };
        let pending = self.load_pending_daily_unlocked()?;
        if !pending.is_empty() {
            let mut changed = false;
            for (run, delta) in &pending {
                if !store.recovered_runs.contains(run) {
                    let day = store.days.entry(delta.day.clone()).or_default();
                    day.tx = day.tx.saturating_add(delta.tx);
                    day.rx = day.rx.saturating_add(delta.rx);
                    changed = true;
                }
            }
            if changed {
                // Only runs in the current file can be replayed.
                store.recovered_runs = pending.into_keys().collect();
                write_json_atomic(&self.daily_traffic_path(), &store)?;
            }
            if let Err(err) = fs::remove_file(self.pending_daily_path()) {
                tracing::warn!("Failed removing recovered traffic deltas: {err}");
            }
        }
        Ok(store)
    }

    // -------------------------------------------------------------------------
    // Fault diagnostics
    // -------------------------------------------------------------------------

    pub fn record_fault(&self, kind: &str, code: i32) {
        let event = KsuFaultEventDto {
            time: now_millis(),
            process: "DAEMON".into(),
            kind: kind.into(),
            code,
            pid: std::process::id() as i32,
        };
        let _guard = self.lock.lock();
        let mut resp = self.load_diagnostics_unlocked();
        resp.events.push(event);
        if resp.events.len() > MAX_DIAGNOSTICS_EVENTS {
            let excess = resp.events.len() - MAX_DIAGNOSTICS_EVENTS;
            resp.events.drain(..excess);
        }
        let _ = write_json_atomic(&self.diagnostics_path(), &resp);
    }

    pub fn read_diagnostics(&self) -> KsuDiagnosticsResponse {
        let _guard = self.lock.lock();
        self.load_diagnostics_unlocked()
    }

    pub fn clear_diagnostics(&self) -> Result<()> {
        let _guard = self.lock.lock();
        write_json_atomic(&self.diagnostics_path(), &KsuDiagnosticsResponse::default())
    }

    fn load_diagnostics_unlocked(&self) -> KsuDiagnosticsResponse {
        let path = self.diagnostics_path();
        if !path.exists() {
            return KsuDiagnosticsResponse::default();
        }
        read_text_nofollow(&path)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default()
    }
}

pub fn now_unix_secs() -> i64 {
    OffsetDateTime::now_utc().unix_timestamp()
}

pub fn now_millis() -> i64 {
    (OffsetDateTime::now_utc().unix_timestamp_nanos() / 1_000_000) as i64
}

/// Serving, crash recovery, and offline cleanup all require this lease.
/// Never unlink the lock file: another opener must see the same inode.
pub fn lock_data_dir(path: &Path) -> Result<File> {
    use std::os::unix::fs::OpenOptionsExt;
    ensure_private_dir(path)?;
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path.join("daemon.lock"))?;
    if !lock.metadata()?.is_file() {
        anyhow::bail!("Expected regular daemon lock");
    }
    // Use the same nonblocking flock as the core on Android. The lock is
    // held by the returned descriptor for the entire serve/cleanup lifetime.
    match meowz_common::fs_util::try_lock_exclusive(&lock) {
        Ok(()) => Ok(lock),
        Err(err @ std::fs::TryLockError::WouldBlock) => {
            Err(err).context("Daemon or offline cleanup already holds this data directory")
        }
        Err(std::fs::TryLockError::Error(err)) => Err(err).context("Failed to lock daemon.lock"),
    }
}

pub fn ensure_private_dir(path: &Path) -> Result<()> {
    if let Ok(meta) = fs::symlink_metadata(path) {
        if meta.file_type().is_symlink() {
            anyhow::bail!("Refusing symlink directory: {}", path.display());
        }
        if !meta.is_dir() {
            anyhow::bail!("Expected directory at {}", path.display());
        }
    } else {
        fs::create_dir_all(path).with_context(|| format!("create directory {}", path.display()))?;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o700));
    }
    Ok(())
}

/// An optional file only defaults when the open itself reports ENOENT.
/// In particular a dangling symlink, non-regular file or permission error is fatal.
pub fn read_optional_text(path: &Path) -> Result<Option<String>> {
    match read_text_nofollow(path) {
        Ok(text) => Ok(Some(text)),
        Err(err)
            if err
                .downcast_ref::<io::Error>()
                .is_some_and(|e| e.kind() == io::ErrorKind::NotFound) =>
        {
            Ok(None)
        }
        Err(err) => Err(err),
    }
}

pub fn read_text_nofollow(path: &Path) -> Result<String> {
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = opts
        .open(path)
        .with_context(|| format!("open {}", path.display()))?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        anyhow::bail!("Not a regular file: {}", path.display());
    }
    if meta.len() > MAX_FILE_BYTES {
        anyhow::bail!("File exceeds maximum size: {}", path.display());
    }
    let mut out = String::new();
    file.take(MAX_FILE_BYTES + 1).read_to_string(&mut out)?;
    Ok(out)
}

pub fn write_json_atomic<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    let text = serde_json::to_string_pretty(value)?;
    write_text_atomic(path, &text)
}

pub fn write_text_atomic(path: &Path, contents: &str) -> Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| anyhow!("path has no parent: {}", path.display()))?;
    ensure_private_dir(parent)?;
    if let Ok(meta) = fs::symlink_metadata(path) {
        if meta.file_type().is_symlink() {
            anyhow::bail!("Refusing to overwrite symlink: {}", path.display());
        }
    }
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let file_name = path.file_name().and_then(|n| n.to_str()).unwrap_or("state");
    let tmp_path = parent.join(format!(".{file_name}.tmp.{}.{seq}", std::process::id()));
    let mut opts = OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
        opts.custom_flags(libc::O_NOFOLLOW);
        let _ = fs::remove_file(&tmp_path);
        let mut file = opts
            .open(&tmp_path)
            .with_context(|| format!("create temp {}", tmp_path.display()))?;
        file.set_permissions(fs::Permissions::from_mode(0o600))?;
        file.write_all(contents.as_bytes())?;
        file.sync_all()?;
        drop(file);
    }
    #[cfg(not(unix))]
    {
        let mut file = opts.open(&tmp_path)?;
        file.write_all(contents.as_bytes())?;
        file.sync_all()?;
        drop(file);
    }
    if let Err(err) = fs::rename(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err).with_context(|| format!("rename into {}", path.display()));
    }
    if let Ok(dir) = File::open(parent) {
        let _ = dir.sync_all();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::KsuTunPlanDto;

    #[test]
    fn daemon_lease_interoperates_with_flock_without_replacing_the_file() {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::MetadataExt;

        let _lease_window = crate::TEST_FORK_GATE.blocking_read();
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.lock");
        fs::write(&path, b"existing").unwrap();
        let peer = File::open(&path).unwrap();
        let inode = peer.metadata().unwrap().ino();
        let owner = lock_data_dir(dir.path()).unwrap();
        // SAFETY: peer owns a separate live descriptor for the same inode.
        let try_native = || unsafe { libc::flock(peer.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
        assert_eq!(try_native(), -1);
        assert_eq!(io::Error::last_os_error().kind(), io::ErrorKind::WouldBlock);
        drop(owner);
        assert_eq!(try_native(), 0);
        let err = lock_data_dir(dir.path()).unwrap_err();
        assert!(matches!(
            err.downcast_ref::<std::fs::TryLockError>(),
            Some(std::fs::TryLockError::WouldBlock)
        ));
        drop(peer);
        let next = lock_data_dir(dir.path()).unwrap();
        assert_eq!(next.metadata().unwrap().ino(), inode);
        assert_eq!(fs::read(path).unwrap(), b"existing");
    }

    #[test]
    fn daemon_toml_parses_hex_and_arrays() {
        let mut cfg = DaemonConfig::default();
        cfg.parse_toml(
            r#"
            # comment
            allow_app_manage = false
            allowed_app_packages = ["com.example.ksu"]
            allowed_app_uids = [10234, 10235]
            enforce_selinux = false
            socket_path = "/tmp/test.sock"
            firewall_backend = "iptables"
            bypass_ifaces = ["rt*", "wg*"]
            route_table = 252
            route_rule_priority = 9700
            bypass_mark = 0x00400000
            intercept_mark = 0x0080_0000
            "#,
        )
        .unwrap();
        cfg.validate().unwrap();
        assert!(!cfg.allow_app_manage);
        assert_eq!(cfg.allowed_app_uids, vec![10234, 10235]);
        assert_eq!(cfg.firewall_backend, "iptables");
        assert_eq!(cfg.bypass_mark, 0x0040_0000);
        assert_eq!(cfg.intercept_mark, 0x0080_0000);
    }

    #[test]
    fn daemon_toml_validates_decoded_interface_patterns_for_both_backends() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.toml");
        let load = |pattern: &str| {
            let patterns = serde_json::json!(["rt*", pattern]);
            fs::write(&path, format!("bypass_ifaces = {patterns}")).unwrap();
            DaemonConfig::load(&path)
        };
        for pattern in ["zt+", "br-lan.1", "rmnet_ims*", "abcdefghijklmno"] {
            assert_eq!(load(pattern).unwrap().bypass_ifaces[1], pattern);
        }
        for pattern in [
            "",
            "*",
            "+",
            "zt*+",
            "zt**",
            "z+t",
            "zt 0",
            "zt\n0",
            "zt\t0",
            "zt\0",
            "zt:0",
            "zt/0",
            "zt\"0",
            "zt;0",
            "abcdefghijklmnop",
            "abcdefghijklmno*",
        ] {
            let err = load(pattern).unwrap_err();
            assert!(
                err.to_string().contains("bypass_ifaces[1]"),
                "{pattern:?}: {err}"
            );
        }
    }

    #[test]
    fn daemon_toml_cannot_claim_netd_rusttier_or_system_routes() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.toml");
        for line in [
            "route_table = 0",
            "route_table = 250",
            "route_table = 253",
            "route_table = 254",
            "route_table = 255",
            "route_rule_priority = 0",
            "route_rule_priority = 9498",
            "route_rule_priority = 9499",
            "route_rule_priority = 9500",
            "bypass_mark = 0",
            "bypass_mark = 0x0018_0000",
            "intercept_mark = 0",
            "intercept_mark = 0x0020_0001",
            "bypass_mark = 0x0020_0000",
        ] {
            fs::write(&path, line).unwrap();
            let err = DaemonConfig::load(&path).unwrap_err();
            assert!(
                err.to_string().contains(line.split_once(' ').unwrap().0),
                "{line}: {err}"
            );
        }
        for priority in [9497, 9501, 9600] {
            fs::write(&path, format!("route_rule_priority = {priority}")).unwrap();
            DaemonConfig::load(&path).unwrap();
        }
    }

    #[test]
    fn failed_profile_index_commit_preserves_content_backup_and_applied_version() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let a = store
            .add_profile(
                "A".into(),
                "url".into(),
                "original".into(),
                Default::default(),
                true,
                24,
            )
            .unwrap();
        let mut edit = store
            .edited_candidate(a.id, Some("edit"), &Default::default())
            .unwrap();
        edit.applied_yaml = "last working".into();
        let current = store.publish_profile(&edit, false, true).unwrap();
        let (_, candidate) = store.prepare_refresh(&current, "new", None, false).unwrap();
        let result = store.publish_profile_with(&candidate.unwrap(), true, true, |_| {
            anyhow::bail!("index failure")
        });
        assert!(result.is_err());
        let reopened = Store::open(dir.path())
            .unwrap()
            .get_selected_profile()
            .unwrap()
            .unwrap();
        assert_eq!(reopened.yaml_content, "edit");
        assert_eq!(reopened.yaml_backup, "original");
        assert_eq!(reopened.applied_yaml, "last working");
        assert_eq!(reopened.last_updated, current.last_updated);
        let stale = crate::protocol::KsuExpectedProfile {
            expected_yaml: Some("original".into()),
            ..Default::default()
        };
        for yaml in [Some("late"), None] {
            assert!(matches!(
                store.edited_candidate(a.id, yaml, &stale),
                Err(StoreError::RevisionConflict { .. })
            ));
        }
        let reverted = store
            .edited_candidate(a.id, None, &Default::default())
            .unwrap();
        let saved = store.publish_profile(&reverted, false, true).unwrap();
        assert_eq!(saved.yaml_content, "original");
        assert!(saved.yaml_backup.is_empty());
    }

    #[test]
    fn settings_optimistic_lock_rejects_stale_revision() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let initial = store.load_settings().unwrap();
        assert_eq!(initial.revision, 1);

        let (updated, _) = store
            .patch_settings(KsuSettingsPatch {
                expected_revision: Some(1),
                mode: Some("system_proxy".into()),
                tun_address_plan: Some(KsuTunPlanDto {
                    ipv4_subnet: "10.90.0.0/24".into(),
                    ipv6_subnet: "fd7b::/126".into(),
                }),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(updated.revision, 2);
        assert_eq!(updated.settings.mode, KsuProxyMode::SystemProxy);

        let err = store
            .patch_settings(KsuSettingsPatch {
                expected_revision: Some(1),
                mode: Some("tun".into()),
                ..Default::default()
            })
            .unwrap_err();
        assert!(matches!(err, StoreError::RevisionConflict { .. }));
    }

    #[cfg(unix)]
    #[test]
    fn read_and_write_refuse_symlinks() {
        let dir = tempfile::tempdir().unwrap();
        let target = dir.path().join("target.txt");
        let link = dir.path().join("link.txt");
        fs::write(&target, "secret").unwrap();
        std::os::unix::fs::symlink(&target, &link).unwrap();
        assert!(read_text_nofollow(&link).is_err());
        assert!(write_text_atomic(&link, "overwrite").is_err());
    }

    #[test]
    fn daily_traffic_rolls_over_at_local_midnight_and_month_boundary() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        let plus_8 = meowz_common::traffic_ledger::TimeZone {
            offset: 8 * 3600,
            next: None,
        };
        // 2026-12-30T15:59:59Z -> 2026-12-30 23:59:59+08:00
        let dec30_late = 1_798_646_399;
        // 2026-12-30T16:00:01Z -> 2026-12-31 00:00:01+08:00
        let dec31_early = 1_798_646_401;
        // 2026-12-31T16:00:01Z -> 2027-01-01 00:00:01+08:00
        let jan01_early = 1_798_732_801;

        store
            .add_daily_traffic_at(10, 20, dec30_late, plus_8)
            .unwrap();
        store
            .add_daily_traffic_at(30, 40, dec31_early, plus_8)
            .unwrap();

        let dec31 = store.read_daily_traffic_at(dec31_early, plus_8).unwrap();
        assert_eq!(dec31.today.tx, 30);
        assert_eq!(dec31.today.rx, 40);
        assert_eq!(dec31.this_month.tx, 40);
        assert_eq!(dec31.this_month.rx, 60);

        store
            .add_daily_traffic_at(5, 6, jan01_early, plus_8)
            .unwrap();
        store
            .defer_final_daily_delta("dec31", 2, 3, dec31_early, plus_8)
            .unwrap();
        let jan01 = store.read_daily_traffic_at(jan01_early, plus_8).unwrap();
        assert_eq!(jan01.today.tx, 5);
        assert_eq!(jan01.today.rx, 6);
        assert_eq!(jan01.this_month.tx, 5);
        assert_eq!(jan01.this_month.rx, 6);
        let dec31 = store.read_daily_traffic_at(dec31_early, plus_8).unwrap();
        assert_eq!((dec31.today.tx, dec31.today.rx), (32, 43));
        assert_eq!((dec31.this_month.tx, dec31.this_month.rx), (42, 63));
    }
}
