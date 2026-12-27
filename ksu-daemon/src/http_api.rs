//! Axum router implementing all `/ksu/*` endpoints from `docs/KSU_PROTOCOL.md`
//! and delegating root `/` Clash API + WebSocket traffic to the active engine's
//! `ApiServer::trusted_local_router()`.

use std::sync::Arc;

use axum::extract::{ConnectInfo, DefaultBodyLimit, Path, Query, Request, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use meowz_common::logbook::{self, Level as LogbookLevel, Query as LogbookQuery};
use meowz_common::traffic_ledger::{self, GroupBy, Query as LedgerQuery};
use serde::Deserialize;
use serde_json::{json, Value};
use tower::ServiceExt;

use crate::android_net::PortConflictError;
use crate::config_patch::{lookup_ip_geo, preview_profile_overrides, OverrideSection};
use crate::peer_auth::{enforce_manage_policy, PeerAuthConfig, PeerIdentity};
use crate::protocol::{
    KsuAddLocalRequest, KsuAddSubscriptionRequest, KsuAutoUpdateRequest, KsuDnsApplyRequest,
    KsuDuplicateRequest, KsuErrorBody, KsuFallbackGeoIpResponse, KsuJsonPayloadResponse,
    KsuOkResponse, KsuOverrideSectionRequest, KsuPingResponse, KsuProbeRequest,
    KsuProfilesResponse, KsuRefreshRequest, KsuRefreshResponse, KsuSelectedProxyRequest,
    KsuSettingsPatch, KsuStartRuntimeRequest, KsuUpdateProfileRequest, KsuUpdateYamlRequest,
    KsuValidateConfigRequest, KsuValidationResponse, KsuYamlRequest, DAEMON_VERSION,
    ENGINE_VERSION, PROTOCOL_VERSION,
};
use crate::runtime::EngineManager;
use crate::storage::StoreError;

#[derive(Clone)]
pub struct AppContext {
    pub engine: Arc<EngineManager>,
    pub auth: PeerAuthConfig,
}

pub fn build_router(engine: Arc<EngineManager>, auth: PeerAuthConfig) -> Router {
    let ctx = AppContext {
        engine,
        auth: auth.clone(),
    };
    Router::new()
        // Health & lifecycle
        .route("/ksu/ping", get(ping))
        .route("/ksu/status", get(status))
        .route("/ksu/runtime/start", post(runtime_start))
        .route("/ksu/runtime/stop", post(runtime_stop))
        .route("/ksu/runtime/restart", post(runtime_restart))
        .route("/ksu/runtime/reload", post(runtime_reload))
        .route("/ksu/settings", patch(patch_settings))
        // Profiles
        .route("/ksu/profiles", get(list_profiles))
        .route("/ksu/profiles/subscription", post(add_subscription))
        .route(
            "/ksu/profiles/local",
            post(add_local).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route(
            "/ksu/profiles/{id}",
            get(get_profile).put(update_profile).delete(delete_profile),
        )
        .route("/ksu/profiles/{id}/auto-update", patch(set_auto_update))
        .route("/ksu/profiles/{id}/select", post(select_profile))
        .route("/ksu/profiles/{id}/duplicate", post(duplicate_profile))
        .route("/ksu/profiles/{id}/refresh", post(refresh_profile))
        .route(
            "/ksu/profiles/{id}/yaml",
            put(update_yaml).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route(
            "/ksu/profiles/{id}/revert-yaml",
            post(revert_yaml).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route(
            "/ksu/profiles/{id}/selected-proxy",
            put(save_selected_proxy),
        )
        // Validation & overrides
        .route(
            "/ksu/config/validate",
            post(validate_config).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route(
            "/ksu/config/validate-structure",
            post(validate_structure).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route(
            "/ksu/config/preview-overrides",
            post(preview_overrides).layer(DefaultBodyLimit::max(32 * 1024 * 1024)),
        )
        .route("/ksu/overrides/global", get(load_global_override))
        .route(
            "/ksu/overrides/global/section",
            put(save_global_override_section),
        )
        .route("/ksu/overrides/profiles/{id}", get(load_profile_override))
        .route(
            "/ksu/overrides/profiles/{id}/section",
            put(save_profile_override_section),
        )
        // DNS & GeoX
        .route("/ksu/dns/settings", get(load_dns))
        .route("/ksu/dns/apply", post(apply_dns))
        .route("/ksu/dns/status", get(dns_status))
        .route("/ksu/geox/fallback-country", get(fallback_geoip))
        .route("/ksu/geox/lookup", get(geoip_lookup))
        // Probes, history & diagnostics
        .route("/ksu/probes", post(run_probe))
        .route("/ksu/probes/{id}", delete(cancel_probe))
        .route("/ksu/logbook", get(read_logbook))
        .route(
            "/ksu/traffic/ledger",
            get(read_traffic_ledger).delete(clear_traffic_ledger),
        )
        .route("/ksu/traffic/daily", get(read_daily_traffic))
        .route(
            "/ksu/diagnostics",
            get(read_diagnostics).delete(clear_diagnostics),
        )
        // Delegate root Clash API + WS upgrades to the running engine's trusted local router
        .fallback(delegate_clash)
        .with_state(ctx)
        .layer(axum::middleware::from_fn_with_state(
            auth,
            enforce_manage_policy,
        ))
}

fn error_response(status: StatusCode, error: &str, message: impl Into<String>) -> Response {
    (status, Json(KsuErrorBody::new(error, message))).into_response()
}

fn store_error_response(err: StoreError) -> Response {
    match err {
        StoreError::RevisionConflict { message, .. } => (
            StatusCode::CONFLICT,
            Json(KsuErrorBody::with_code(
                "revision_conflict",
                message,
                "revision_conflict",
            )),
        )
            .into_response(),
        StoreError::NotFound(message) => {
            error_response(StatusCode::NOT_FOUND, "not_found", message)
        }
        StoreError::InvalidInput(message) => {
            error_response(StatusCode::BAD_REQUEST, "invalid_input", message)
        }
        // Selecting or editing a running profile may also replace listeners.
        StoreError::Io(err) => runtime_error_response("io_error", err),
    }
}

// -----------------------------------------------------------------------------
// Health & lifecycle
// -----------------------------------------------------------------------------

async fn ping(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(KsuPingResponse {
        ok: true,
        pid: std::process::id() as i32,
        daemon_version: DAEMON_VERSION.into(),
        engine_version: ENGINE_VERSION.into(),
        protocol_version: PROTOCOL_VERSION,
        allow_app_manage: ctx.auth.allow_app_manage,
    })
}

async fn status(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(ctx.engine.status())
}

fn runtime_error_response(fallback_error: &str, err: anyhow::Error) -> Response {
    if let Some(conflict) = err.downcast_ref::<PortConflictError>() {
        return (
            StatusCode::CONFLICT,
            Json(KsuErrorBody::with_code(
                "port_in_use",
                conflict.to_string(),
                "port_in_use",
            )),
        )
            .into_response();
    }
    if let Some(stage) = err.downcast_ref::<crate::runtime::StartIssue>() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(KsuErrorBody::with_code(
                fallback_error,
                stage.to_string(),
                stage.code(),
            )),
        )
            .into_response();
    }
    error_response(
        StatusCode::INTERNAL_SERVER_ERROR,
        fallback_error,
        "Daemon request failed".to_owned(),
    )
}

async fn runtime_start(
    State(ctx): State<AppContext>,
    body: Option<Json<KsuStartRuntimeRequest>>,
) -> Response {
    let profile_id = body.and_then(|Json(b)| b.profile_id);
    match ctx.engine.start(profile_id).await {
        Ok(st) => Json(st).into_response(),
        Err(err) => runtime_error_response("start_failed", err),
    }
}

async fn runtime_stop(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(ctx.engine.stop().await)
}

async fn runtime_restart(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.restart(None).await {
        Ok(st) => Json(st).into_response(),
        Err(err) => runtime_error_response("restart_failed", err),
    }
}

async fn runtime_reload(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.reload().await {
        Ok(st) => Json(st).into_response(),
        Err(err) => runtime_error_response("reload_failed", err),
    }
}

async fn patch_settings(
    State(ctx): State<AppContext>,
    ConnectInfo(peer): ConnectInfo<PeerIdentity>,
    Json(patch): Json<KsuSettingsPatch>,
) -> Response {
    match ctx.engine.apply_settings_patch(patch, peer.role).await {
        Ok(st) => Json(st).into_response(),
        Err(err) => store_error_response(err),
    }
}

// -----------------------------------------------------------------------------
// Profiles
// -----------------------------------------------------------------------------

async fn list_profiles(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.store.list_profiles() {
        Ok(profiles) => Json(KsuProfilesResponse { profiles }).into_response(),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

async fn get_profile(State(ctx): State<AppContext>, Path(id): Path<i64>) -> Response {
    match ctx.engine.store.get_profile(id) {
        Ok(Some(profile)) => Json(profile).into_response(),
        Ok(None) => error_response(StatusCode::NOT_FOUND, "not_found", "Profile not found"),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

async fn add_subscription(
    State(ctx): State<AppContext>,
    Json(req): Json<KsuAddSubscriptionRequest>,
) -> Response {
    let (yaml, user_info) = match ctx.engine.fetch_subscription(&req.url).await {
        Ok(v) => v,
        Err(err) => {
            return error_response(
                StatusCode::BAD_GATEWAY,
                "subscription_fetch_failed",
                err.to_string(),
            );
        }
    };
    if ctx.engine.validate_structure(&yaml).await.is_some() {
        return error_response(
            StatusCode::BAD_REQUEST,
            "invalid_profile",
            "Subscription validation failed",
        );
    }
    match ctx.engine.store.add_profile(
        req.name,
        req.url,
        yaml,
        user_info,
        req.auto_update,
        req.update_interval_hours,
    ) {
        Ok(profile) => (StatusCode::OK, Json(profile)).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn add_local(State(ctx): State<AppContext>, Json(req): Json<KsuAddLocalRequest>) -> Response {
    match ctx.engine.store.add_profile(
        req.name,
        String::new(),
        req.yaml_content,
        Default::default(),
        false,
        24,
    ) {
        Ok(profile) => (StatusCode::OK, Json(profile)).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn update_profile(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuUpdateProfileRequest>,
) -> Response {
    match ctx.engine.update_profile_meta(id, req.name, req.url).await {
        Ok(profile) => Json(profile).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn set_auto_update(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuAutoUpdateRequest>,
) -> Response {
    match ctx
        .engine
        .set_auto_update(id, req.enabled, req.interval_hours)
        .await
    {
        Ok(profile) => Json(profile).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn select_profile(State(ctx): State<AppContext>, Path(id): Path<i64>) -> Response {
    match ctx.engine.select_profile(id).await {
        Ok(status) => Json(status).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn duplicate_profile(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuDuplicateRequest>,
) -> Response {
    match ctx.engine.store.duplicate_profile(id, req.name) {
        Ok(Some(profile)) => Json(profile).into_response(),
        Ok(None) => error_response(StatusCode::NOT_FOUND, "not_found", "Profile not found"),
        Err(err) => store_error_response(err),
    }
}

async fn refresh_profile(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    body: Option<Json<KsuRefreshRequest>>,
) -> Response {
    let only_if_unedited = body.is_some_and(|Json(r)| r.only_if_unedited);
    let existing = match ctx.engine.store.get_profile(id) {
        Ok(Some(p)) => p,
        Ok(None) => {
            return Json(KsuRefreshResponse {
                outcome: "skipped".into(),
                result: "Removed".into(),
                profile: None,
            })
            .into_response();
        }
        Err(err) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "store_error",
                format!("{err:#}"),
            );
        }
    };
    if existing.url.trim().is_empty() {
        return Json(KsuRefreshResponse {
            outcome: "skipped".into(),
            result: "Local".into(),
            profile: Some(existing),
        })
        .into_response();
    }
    let (yaml, user_info) = match ctx.engine.fetch_subscription(&existing.url).await {
        Ok(v) => v,
        Err(err) => {
            return error_response(
                StatusCode::BAD_GATEWAY,
                "subscription_fetch_failed",
                err.to_string(),
            );
        }
    };
    if ctx.engine.validate_structure(&yaml).await.is_some() {
        return error_response(
            StatusCode::BAD_REQUEST,
            "invalid_profile",
            "Subscription validation failed",
        );
    }
    match ctx
        .engine
        .refresh_profile(&existing, &yaml, user_info, only_if_unedited)
        .await
    {
        Ok(response) => Json(response).into_response(),
        // Only typed listener conflicts can pass through the subscription
        // redaction boundary. Never use the free-form error as an API body.
        Err(StoreError::Io(err)) if !err.is::<PortConflictError>() => {
            let status = ctx.engine.status();
            let message = match status.runtime.last_error_code.as_deref() {
                Some("profile_restored") => "Subscription failed, previous profile restarted",
                Some("profile_restore_failed") => {
                    "Subscription failed and the previous profile could not restart"
                }
                _ => "Subscription validation or commit failed",
            };
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "refresh_failed", message)
        }
        Err(err) => store_error_response(err),
    }
}

async fn update_yaml(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuUpdateYamlRequest>,
) -> Response {
    match ctx
        .engine
        .edit_profile(id, Some(&req.yaml_content), &req.expected)
        .await
    {
        Ok(profile) => Json(profile).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn revert_yaml(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    body: axum::body::Bytes,
) -> Response {
    let expected = if body.is_empty() {
        Default::default()
    } else {
        match serde_json::from_slice(&body) {
            Ok(expected) => expected,
            Err(_) => {
                return error_response(
                    StatusCode::BAD_REQUEST,
                    "invalid_input",
                    "Invalid expected profile",
                )
            }
        }
    };
    match ctx.engine.edit_profile(id, None, &expected).await {
        Ok(profile) => Json(profile).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn save_selected_proxy(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuSelectedProxyRequest>,
) -> Response {
    match ctx.engine.store.save_selected_proxy(id, req.proxy_name) {
        Ok(()) => Json(KsuOkResponse { ok: true }).into_response(),
        Err(err) => store_error_response(err),
    }
}

async fn delete_profile(State(ctx): State<AppContext>, Path(id): Path<i64>) -> Response {
    match ctx.engine.delete_profile(id).await {
        Ok(()) => Json(KsuOkResponse { ok: true }).into_response(),
        Err(err) => store_error_response(err),
    }
}

// -----------------------------------------------------------------------------
// Validation & overrides
// -----------------------------------------------------------------------------

async fn validate_config(
    State(ctx): State<AppContext>,
    Json(req): Json<KsuValidateConfigRequest>,
) -> impl IntoResponse {
    let error = ctx
        .engine
        .validate_config(
            &req.yaml,
            &req.dns_settings_json,
            &req.dns_wire_override_json,
        )
        .await;
    Json(KsuValidationResponse { error })
}

async fn validate_structure(
    State(ctx): State<AppContext>,
    Json(req): Json<KsuYamlRequest>,
) -> impl IntoResponse {
    let error = ctx.engine.validate_structure(&req.yaml).await;
    Json(KsuValidationResponse { error })
}

async fn preview_overrides(Json(req): Json<KsuYamlRequest>) -> impl IntoResponse {
    let json = preview_profile_overrides(&req.yaml).ok();
    Json(KsuJsonPayloadResponse { json })
}

async fn load_global_override(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.store.load_override_json(None) {
        Ok(json) => Json(KsuJsonPayloadResponse { json }).into_response(),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

async fn save_global_override_section(
    State(ctx): State<AppContext>,
    Json(req): Json<KsuOverrideSectionRequest>,
) -> Response {
    save_override_section_inner(ctx, None, req).await
}

async fn load_profile_override(State(ctx): State<AppContext>, Path(id): Path<i64>) -> Response {
    match ctx.engine.store.load_override_json(Some(id)) {
        Ok(json) => Json(KsuJsonPayloadResponse { json }).into_response(),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

async fn save_profile_override_section(
    State(ctx): State<AppContext>,
    Path(id): Path<i64>,
    Json(req): Json<KsuOverrideSectionRequest>,
) -> Response {
    save_override_section_inner(ctx, Some(id), req).await
}

async fn save_override_section_inner(
    ctx: AppContext,
    profile_id: Option<i64>,
    req: KsuOverrideSectionRequest,
) -> Response {
    let section = match OverrideSection::parse(&req.section) {
        Ok(s) => s,
        Err(err) => {
            return error_response(
                StatusCode::BAD_REQUEST,
                "invalid_section",
                format!("{err:#}"),
            );
        }
    };
    match ctx
        .engine
        .save_override_section(profile_id, section, &req.expected_json, &req.candidate_json)
        .await
    {
        Ok(json) => Json(KsuJsonPayloadResponse { json: Some(json) }).into_response(),
        Err(err) => store_error_response(err),
    }
}

// -----------------------------------------------------------------------------
// DNS & GeoX
// -----------------------------------------------------------------------------

async fn load_dns(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.store.load_dns() {
        Ok(saved) => Json(saved).into_response(),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

async fn apply_dns(
    State(ctx): State<AppContext>,
    Json(req): Json<KsuDnsApplyRequest>,
) -> impl IntoResponse {
    Json(
        ctx.engine
            .apply_dns(
                &req.settings_json,
                req.selected_profile_id,
                req.expected_run_id.as_deref(),
            )
            .await,
    )
}

async fn dns_status(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(crate::protocol::KsuDnsStatusResponse {
        status_json: ctx.engine.dns_status().await,
    })
}

async fn fallback_geoip(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(KsuFallbackGeoIpResponse {
        available: ctx.engine.fallback_geoip_available(),
    })
}

#[derive(Deserialize)]
struct GeoLookupParams {
    ip: String,
}

async fn geoip_lookup(
    State(ctx): State<AppContext>,
    Query(params): Query<GeoLookupParams>,
) -> impl IntoResponse {
    let home = ctx.engine.store.home_dir().to_path_buf();
    let ip = params.ip;
    let info = tokio::task::spawn_blocking(move || lookup_ip_geo(&home, &ip))
        .await
        .unwrap_or_default();
    Json(info)
}

// -----------------------------------------------------------------------------
// Probes, logbook, traffic ledger & diagnostics
// -----------------------------------------------------------------------------

async fn run_probe(State(ctx): State<AppContext>, Json(req): Json<KsuProbeRequest>) -> Response {
    let raw_json = ctx.engine.run_probe(req).await;
    (
        StatusCode::OK,
        [(axum::http::header::CONTENT_TYPE, "application/json")],
        raw_json,
    )
        .into_response()
}

async fn cancel_probe(State(ctx): State<AppContext>, Path(id): Path<i64>) -> impl IntoResponse {
    ctx.engine.cancel_probe(id);
    Json(KsuOkResponse { ok: true })
}

#[derive(Deserialize)]
struct LogbookParams {
    before: Option<u64>,
    since: Option<u64>,
    limit: Option<usize>,
    level: Option<String>,
    kind: Option<String>,
}

async fn read_logbook(
    State(ctx): State<AppContext>,
    Query(params): Query<LogbookParams>,
) -> impl IntoResponse {
    let level = params
        .level
        .as_deref()
        .and_then(|s| s.parse::<LogbookLevel>().ok());
    let query = LogbookQuery {
        before: params.before.filter(|&v| v > 0),
        since: params.since.filter(|&v| v > 0),
        limit: params.limit.filter(|&v| v > 0),
        level,
        kind: params.kind.filter(|s| !s.is_empty()),
        subject: None,
    };
    let dir = ctx.engine.store.home_dir().join(logbook::DIR_NAME);
    let result = tokio::task::spawn_blocking(move || match logbook::query(&query) {
        Some(res) => res,
        None => {
            if let Some(err) = logbook::init_error() {
                Err(std::io::Error::other(err))
            } else {
                logbook::read(&dir, &query)
            }
        }
    })
    .await;
    match result {
        Ok(Ok(page)) => {
            let mut val = serde_json::to_value(page).unwrap_or_else(|_| json!({"entries":[]}));
            if let Some(obj) = val.as_object_mut() {
                obj.insert("error".into(), Value::Null);
            }
            Json(val)
        }
        Ok(Err(err)) => Json(json!({
            "entries": [],
            "rev": 0,
            "more": false,
            "error": err.to_string(),
        })),
        Err(err) => Json(json!({
            "entries": [],
            "rev": 0,
            "more": false,
            "error": err.to_string(),
        })),
    }
}

#[derive(Deserialize)]
struct LedgerParams {
    from: String,
    to: String,
    by: String,
    host: Option<String>,
    app: Option<String>,
    policy: Option<String>,
    interface: Option<String>,
    #[serde(default)]
    sort: traffic_ledger::Sort,
    #[serde(default)]
    order: traffic_ledger::Order,
    limit: Option<u32>,
    #[serde(default)]
    offset: u32,
}

async fn read_traffic_ledger(
    State(ctx): State<AppContext>,
    Query(params): Query<LedgerParams>,
) -> impl IntoResponse {
    let (Some(from_day), Some(to_day)) = (
        traffic_ledger::day_of_date(&params.from),
        traffic_ledger::day_of_date(&params.to),
    ) else {
        return Json(json!({
            "from": params.from,
            "to": params.to,
            "upload": 0,
            "download": 0,
            "requests": 0,
            "rows": [],
            "error": "invalid date range (expected YYYY-MM-DD)",
        }));
    };
    if from_day > to_day {
        return Json(json!({"error": "invalid date range"}));
    }
    let by = match params.by.parse::<GroupBy>() {
        Ok(g) => g,
        Err(msg) => {
            return Json(json!({
                "from": params.from,
                "to": params.to,
                "upload": 0,
                "download": 0,
                "requests": 0,
                "rows": [],
                "error": msg,
            }));
        }
    };
    let query = LedgerQuery {
        from: from_day,
        to: to_day,
        by,
        host: params.host.filter(|s| !s.is_empty()),
        app: params.app.filter(|s| !s.is_empty()),
        policy: params.policy.filter(|s| !s.is_empty()),
        interface: params.interface.filter(|s| !s.is_empty()),
        sort: params.sort,
        order: params.order,
        limit: params.limit,
        offset: params.offset,
    };
    let dir = ctx.engine.store.home_dir().join(traffic_ledger::DIR_NAME);
    let result = tokio::task::spawn_blocking(move || match traffic_ledger::query(&query) {
        Some(res) => res,
        None => {
            if let Some(err) = traffic_ledger::init_error() {
                Err(std::io::Error::other(err))
            } else {
                traffic_ledger::read(&dir, &query)
            }
        }
    })
    .await;
    match result {
        Ok(Ok(report)) => {
            let mut val = serde_json::to_value(report).unwrap_or_else(|_| json!({"rows":[]}));
            if let Some(obj) = val.as_object_mut() {
                obj.insert("error".into(), Value::Null);
            }
            Json(val)
        }
        Ok(Err(err)) => Json(json!({
            "from": params.from,
            "to": params.to,
            "upload": 0,
            "download": 0,
            "requests": 0,
            "rows": [],
            "error": err.to_string(),
        })),
        Err(err) => Json(json!({
            "from": params.from,
            "to": params.to,
            "upload": 0,
            "download": 0,
            "requests": 0,
            "rows": [],
            "error": err.to_string(),
        })),
    }
}

async fn clear_traffic_ledger(State(ctx): State<AppContext>) -> impl IntoResponse {
    let dir = ctx.engine.store.home_dir().join(traffic_ledger::DIR_NAME);
    let ok = tokio::task::spawn_blocking(move || {
        // Failed startup also leaves recording off. Preserve the database until recovery.
        if traffic_ledger::init_error().is_some() {
            return false;
        }
        if traffic_ledger::enabled() {
            traffic_ledger::clear().is_ok()
        } else {
            traffic_ledger::clear_at(&dir).is_ok()
        }
    })
    .await
    .unwrap_or(false);
    Json(KsuOkResponse { ok })
}

async fn read_daily_traffic(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.store.read_daily_traffic() {
        Ok(snapshot) => Json(snapshot).into_response(),
        Err(_) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "traffic_read_failed",
            "Daily traffic history unavailable",
        ),
    }
}

async fn read_diagnostics(State(ctx): State<AppContext>) -> impl IntoResponse {
    Json(ctx.engine.store.read_diagnostics())
}

async fn clear_diagnostics(State(ctx): State<AppContext>) -> Response {
    match ctx.engine.store.clear_diagnostics() {
        Ok(()) => Json(KsuOkResponse { ok: true }).into_response(),
        Err(err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "store_error",
            format!("{err:#}"),
        ),
    }
}

// -----------------------------------------------------------------------------
// Dynamic Clash API + WebSocket fallback delegation
// -----------------------------------------------------------------------------

async fn delegate_clash(State(ctx): State<AppContext>, req: Request) -> Response {
    let Some(router) = ctx.engine.active_clash_router.read().clone() else {
        return error_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "engine_stopped",
            "MeowZ engine is not running",
        );
    };
    match router.oneshot(req).await {
        Ok(resp) => resp.into_response(),
        Err(infallible) => match infallible {},
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn runtime_and_active_profile_writes_return_the_same_safe_conflict_body() {
        let conflict = || {
            anyhow::Error::new(PortConflictError {
                port: 7893,
                proto: "TCP",
                role: "tproxy",
                bind_addr: "[::1]:7893".parse().unwrap(),
            })
            .context("SECRET subscription metadata")
        };
        for response in [
            runtime_error_response("start_failed", conflict()),
            runtime_error_response("restart_failed", conflict()),
            runtime_error_response("reload_failed", conflict()),
            store_error_response(StoreError::from(conflict())),
        ] {
            assert_eq!(response.status(), StatusCode::CONFLICT);
            let body = axum::body::to_bytes(response.into_body(), 4096)
                .await
                .unwrap();
            let json: Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(json["error"], "port_in_use");
            assert_eq!(json["code"], "port_in_use");
            assert!(json["message"].as_str().unwrap().contains("[::1]:7893"));
            assert!(!json.to_string().contains("SECRET"));
        }
        let other = StoreError::from(anyhow::anyhow!("port_in_use"));
        assert_eq!(
            store_error_response(other).status(),
            StatusCode::INTERNAL_SERVER_ERROR
        );
    }
}
