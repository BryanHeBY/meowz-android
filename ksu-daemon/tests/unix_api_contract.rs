use std::collections::HashSet;
use std::net::TcpListener;
use std::sync::Arc;
use std::sync::RwLock as StdRwLock;

use futures_util::{SinkExt, StreamExt};
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::{Method, Request, StatusCode};
use hyper_util::rt::TokioIo;
use ksu_daemon::android_net::PackageUidCache;
use ksu_daemon::cli::{run_cli, CliArgs, CliCommand};
use ksu_daemon::http_api::build_router;
use ksu_daemon::peer_auth::{PeerAuthConfig, PeerAuthUnixListener, PeerIdentity};
use ksu_daemon::runtime::EngineManager;
use ksu_daemon::storage::{DaemonConfig, Store};
use parking_lot::RwLock;
use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener as TokioTcpListener, UnixStream};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;

/// Process-global engine singletons (`HostResolverLease`, `logbook`,
/// `traffic_ledger`) forbid concurrent `EngineManager::start()` calls in one
/// test binary.
static ENGINE_TEST_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

fn current_uid() -> u32 {
    // SAFETY: `getuid()` has no preconditions.
    unsafe { libc::getuid() }
}

fn free_local_port() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind ephemeral port");
    listener.local_addr().unwrap().port()
}

async fn send_unix(
    sock: &std::path::Path,
    method: Method,
    path: &str,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let stream = UnixStream::connect(sock)
        .await
        .expect("connect unix socket");
    let io = TokioIo::new(stream);
    let (mut sender, conn) = hyper::client::conn::http1::handshake(io)
        .await
        .expect("http1 handshake");
    tokio::spawn(async move {
        let _ = conn.await;
    });
    let payload = body.map(|v| v.to_string()).unwrap_or_default();
    let req = Request::builder()
        .method(method)
        .uri(path)
        .header(hyper::header::HOST, "meowz.local")
        .header(hyper::header::CONTENT_TYPE, "application/json")
        .body(Full::new(Bytes::from(payload)))
        .unwrap();
    let resp = sender.send_request(req).await.expect("send request");
    let status = resp.status();
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    let parsed: Value = serde_json::from_slice(&bytes)
        .unwrap_or_else(|_| json!({ "raw": String::from_utf8_lossy(&bytes).into_owned() }));
    (status, parsed)
}

async fn spawn_test_daemon(
    allow_app_manage: bool,
    as_app_role: bool,
) -> (
    tempfile::TempDir,
    std::path::PathBuf,
    Arc<EngineManager>,
    tokio::task::JoinHandle<()>,
) {
    let dir = tempfile::tempdir().unwrap();
    let sock = dir.path().join("meowz.sock");
    let store = Arc::new(Store::open(dir.path()).unwrap());
    let cfg = DaemonConfig {
        allow_app_manage,
        enforce_selinux: false,
        socket_path: sock.to_string_lossy().into_owned(),
        ..Default::default()
    };
    let cfg = Arc::new(cfg);

    let packages = Arc::new(PackageUidCache::new(
        dir.path().join("missing-packages.list"),
    ));
    let engine = EngineManager::new(Arc::clone(&store), Arc::clone(&cfg), Arc::clone(&packages));

    let uid = current_uid();
    let mut allowed_uids = HashSet::new();
    let mut extra_root_uids = HashSet::new();
    if as_app_role {
        allowed_uids.insert(uid);
    } else {
        extra_root_uids.insert(uid);
    }
    let auth = PeerAuthConfig {
        allow_app_manage,
        enforce_selinux: false,
        allowed_packages: Arc::new(Vec::new()),
        allowed_uids: Arc::new(RwLock::new(allowed_uids)),
        extra_root_uids: Arc::new(extra_root_uids),
        package_cache: packages,
    };

    let listener = PeerAuthUnixListener::bind(&sock, auth.clone()).unwrap();
    let router = build_router(Arc::clone(&engine), auth);
    let task = tokio::spawn(async move {
        let _ = axum::serve(
            listener,
            router.into_make_service_with_connect_info::<PeerIdentity>(),
        )
        .await;
    });
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    (dir, sock, engine, task)
}

#[tokio::test]
async fn unix_contract_crud_optimistic_lock_and_engine_lifecycle() {
    let _engine_guard = ENGINE_TEST_LOCK.lock().await;
    let (_dir, sock, engine, server_task) = spawn_test_daemon(true, false).await;

    // 1. Ping & status schema
    let (st, ping) = send_unix(&sock, Method::GET, "/ksu/ping", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(ping["ok"], true);
    assert_eq!(ping["protocolVersion"], 1);
    assert_eq!(ping["allowAppManage"], true);

    let (st, status) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    assert_eq!(st, StatusCode::OK);
    let rev = status["revision"].as_u64().unwrap();
    assert_eq!(status["runtime"]["state"], "stopped");

    // Root Clash endpoints return 503 while stopped.
    let (st, body) = send_unix(&sock, Method::GET, "/version", None).await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "engine_stopped");

    // 2. Settings patch + 409 revision_conflict
    let mixed_port = free_local_port();
    let tproxy_port = free_local_port();
    assert_ne!(mixed_port, tproxy_port);
    let (st, updated) = send_unix(
        &sock,
        Method::PATCH,
        "/ksu/settings",
        Some(json!({
            "expectedRevision": rev,
            "mode": "system_proxy",
            "systemProxyAutoSet": false,
            "mixedPort": mixed_port,
            "tproxyPort": tproxy_port,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "patch failed: {updated}");
    assert_eq!(updated["revision"], rev + 1);
    assert_eq!(updated["settings"]["mode"], "system_proxy");

    let (st, conflict) = send_unix(
        &sock,
        Method::PATCH,
        "/ksu/settings",
        Some(json!({
            "expectedRevision": rev,
            "mode": "tun",
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CONFLICT);
    assert_eq!(conflict["error"], "revision_conflict");

    // 3. Profile CRUD
    let minimal_yaml = r#"
mode: rule
log-level: info
proxies:
  - name: test-direct
    type: direct
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - test-direct
      - DIRECT
rules:
  - MATCH,PROXY
"#;
    let (st, added) = send_unix(
        &sock,
        Method::POST,
        "/ksu/profiles/local",
        Some(json!({
            "name": "LocalTest",
            "yamlContent": minimal_yaml,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "add local failed: {added}");
    let pid = added["id"].as_i64().unwrap();
    assert_eq!(added["selected"], true);

    let (st, list) = send_unix(&sock, Method::GET, "/ksu/profiles", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(list["profiles"].as_array().unwrap().len(), 1);

    let (st, dup) = send_unix(
        &sock,
        Method::POST,
        &format!("/ksu/profiles/{pid}/duplicate"),
        Some(json!({ "name": "Copy" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let dup_id = dup["id"].as_i64().unwrap();

    let (st, edited) = send_unix(
        &sock,
        Method::PUT,
        &format!("/ksu/profiles/{pid}/yaml"),
        Some(json!({ "yamlContent": format!("{minimal_yaml}\n# edited\n") })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(!edited["yamlBackup"].as_str().unwrap().is_empty());

    let (st, reverted) = send_unix(
        &sock,
        Method::POST,
        &format!("/ksu/profiles/{pid}/revert-yaml"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(reverted["yamlContent"].as_str().unwrap(), minimal_yaml);

    let (st, _) = send_unix(
        &sock,
        Method::DELETE,
        &format!("/ksu/profiles/{dup_id}"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // 4. Overrides optimistic section lock
    let base_ov = r#"{"version":1,"ipv6":"INHERIT","appQuic":"INHERIT"}"#;
    let next_ov = r#"{"version":1,"ipv6":"FORCE_OFF","appQuic":"BLOCK_UDP_443"}"#;
    let (st, saved_ov) = send_unix(
        &sock,
        Method::PUT,
        "/ksu/overrides/global/section",
        Some(json!({
            "section": "MAIN",
            "expectedJson": base_ov,
            "candidateJson": next_ov,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "save override failed: {saved_ov}");
    assert!(saved_ov["json"].as_str().unwrap().contains("FORCE_OFF"));

    let (st, ov_conflict) = send_unix(
        &sock,
        Method::PUT,
        "/ksu/overrides/global/section",
        Some(json!({
            "section": "MAIN",
            "expectedJson": base_ov,
            "candidateJson": next_ov,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CONFLICT);
    assert_eq!(ov_conflict["error"], "revision_conflict");

    // 5. Logbook, ledger, diagnostics
    let (st, logbook) = send_unix(&sock, Method::GET, "/ksu/logbook?limit=10", None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(logbook["entries"].is_array());

    let (st, ledger) = send_unix(
        &sock,
        Method::GET,
        "/ksu/traffic/ledger?from=2026-12-01&to=2026-12-25&by=host",
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(ledger["rows"].is_array());

    let (st, diag) = send_unix(&sock, Method::GET, "/ksu/diagnostics", None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(diag["events"].is_array());

    // 6. Real MeowZ engine start -> Clash REST + WS /traffic -> stop -> restart -> stop
    for cycle in 1..=2 {
        let (st, started) = send_unix(
            &sock,
            Method::POST,
            "/ksu/runtime/start",
            Some(json!({ "profileId": pid })),
        )
        .await;
        assert_eq!(st, StatusCode::OK, "cycle {cycle} start failed: {started}");
        assert_eq!(started["runtime"]["state"], "connected");
        assert_eq!(started["runtime"]["actualMode"], "system_proxy");
        assert!(started["sessionStats"]["wifiEthernet"]["upload"].is_u64());
        assert!(started["sessionStats"]["wifiEthernet"]["download"].is_u64());

        // Advanced sets a durable preference. It must not silently switch
        // live routes. The second cycle consumes the saved mode on boot.
        let (_, live) = send_unix(&sock, Method::GET, "/configs", None).await;
        assert_eq!(live["mode"], if cycle == 1 { "rule" } else { "global" });
        let rev = started["revision"].as_u64().unwrap();
        let (bad, _) = send_unix(
            &sock,
            Method::PATCH,
            "/ksu/settings",
            Some(json!({"expectedRevision":rev,"routeMode":"direct","nextRouteMode":"global"})),
        )
        .await;
        assert_eq!(bad, StatusCode::BAD_REQUEST);
        let (st, next) = send_unix(
            &sock,
            Method::PATCH,
            "/ksu/settings",
            Some(json!({"expectedRevision":rev,"nextRouteMode":if cycle==1 {"global"} else {""}})),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(next["revision"], rev + 1);
        if cycle == 1 {
            assert_eq!(next["settings"]["routeMode"], "global");
        } else {
            assert!(next["settings"]["routeMode"].is_null());
        }
        let (_, current) = send_unix(&sock, Method::GET, "/configs", None).await;
        assert_eq!(current["mode"], live["mode"]);
        assert_eq!(next["runtime"]["runId"], started["runtime"]["runId"]);

        // Root Clash API routes on synthetic Host: meowz.local
        let (st, ver) = send_unix(&sock, Method::GET, "/version", None).await;
        assert_eq!(st, StatusCode::OK, "cycle {cycle} /version failed: {ver}");
        assert!(ver["version"].is_string());

        let (st, proxies) = send_unix(&sock, Method::GET, "/proxies", None).await;
        assert_eq!(st, StatusCode::OK);
        assert!(proxies["proxies"]["PROXY"].is_object());

        let (st, rules) = send_unix(&sock, Method::GET, "/rules", None).await;
        assert_eq!(st, StatusCode::OK);
        assert!(!rules["rules"].as_array().unwrap().is_empty());

        // Real WebSocket /traffic upgrade over Unix socket (including Ping/Pong + Close)
        let ws_stream = UnixStream::connect(&sock).await.expect("connect ws unix");
        let ws_req = "ws://meowz.local/traffic".into_client_request().unwrap();
        let (mut ws, _) = tokio_tungstenite::client_async(ws_req, ws_stream)
            .await
            .expect("WS /traffic upgrade over unix socket");
        use tokio_tungstenite::tungstenite::Message as WsMessage;
        ws.send(WsMessage::Ping(b"ksu-hb".as_slice().into()))
            .await
            .expect("send WS Ping");
        let pong_deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(500);
        let mut got_pong = false;
        while !got_pong {
            let rem = pong_deadline.saturating_duration_since(tokio::time::Instant::now());
            assert!(
                !rem.is_zero(),
                "timed out waiting for WS Pong over unix socket"
            );
            match tokio::time::timeout(rem, ws.next())
                .await
                .expect("WS /traffic Pong timeout")
                .expect("WS /traffic stream ended before Pong")
                .expect("WS /traffic frame error")
            {
                WsMessage::Pong(payload) => {
                    assert_eq!(payload.as_ref(), b"ksu-hb");
                    got_pong = true;
                }
                WsMessage::Text(_) => {}
                other => panic!("unexpected WS frame before Pong: {other:?}"),
            }
        }
        let sample_text = loop {
            match tokio::time::timeout(std::time::Duration::from_secs(5), ws.next())
                .await
                .expect("WS /traffic frame timeout")
                .expect("WS /traffic stream ended")
                .expect("WS /traffic frame error")
            {
                WsMessage::Text(text) => break text.to_string(),
                WsMessage::Pong(_) => panic!("unexpected duplicate Pong"),
                _ => continue,
            }
        };
        let sample: Value = serde_json::from_str(&sample_text).expect("WS frame JSON");
        assert!(sample["up"].is_u64());
        assert!(sample["down"].is_u64());
        if cycle == 1 {
            // Verify graceful client Close on first cycle; cycle 2 keeps WS open
            // across engine stop to verify server shutdown termination.
            ws.send(WsMessage::Close(None))
                .await
                .expect("send WS Close");
            let close_deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(1);
            loop {
                let rem = close_deadline.saturating_duration_since(tokio::time::Instant::now());
                assert!(!rem.is_zero(), "WS /traffic did not close cleanly");
                match tokio::time::timeout(rem, ws.next()).await {
                    Ok(Some(Ok(WsMessage::Close(_))) | None) => break,
                    Ok(Some(Ok(_))) => continue,
                    Ok(Some(Err(err))) => panic!("unexpected WS close error: {err}"),
                    Err(_) => panic!("WS /traffic did not close cleanly"),
                }
            }
        }

        // Stop closes WS and returns /version to 503
        let (st, stopped) = send_unix(&sock, Method::POST, "/ksu/runtime/stop", None).await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(stopped["runtime"]["state"], "stopped");

        let (st, after) = send_unix(&sock, Method::GET, "/version", None).await;
        assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(after["error"], "engine_stopped");
        drop(ws);
    }

    engine.stop().await;
    server_task.abort();
}

#[tokio::test]
async fn read_only_daemon_rejects_app_mutations_with_403_manage_disabled() {
    let (_dir, sock, _engine, server_task) = spawn_test_daemon(false, true).await;

    let (st, status) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(status["allowAppManage"], false);

    // Pure validation POST remains allowed
    let (st, _) = send_unix(
        &sock,
        Method::POST,
        "/ksu/config/validate-structure",
        Some(json!({ "yaml": "mode: rule\n" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // Mutations on /ksu/* and Clash routes return 403 manage_disabled
    for (method, path) in [
        (Method::POST, "/ksu/runtime/start"),
        (Method::PATCH, "/ksu/settings"),
        (Method::DELETE, "/ksu/profiles/1"),
        (Method::PUT, "/proxies/GLOBAL"),
    ] {
        let (st, body) = send_unix(&sock, method, path, Some(json!({}))).await;
        assert_eq!(
            st,
            StatusCode::FORBIDDEN,
            "expected 403 for {path}, got {body}"
        );
        assert_eq!(body["error"], "manage_disabled");
    }

    server_task.abort();
}

const MINIMAL_TEST_YAML: &str = r#"
mode: rule
log-level: info
proxies:
  - name: test-direct
    type: direct
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - test-direct
      - DIRECT
rules:
  - MATCH,PROXY
"#;

type MockHttpResponse = (String, Vec<(String, String)>, &'static str);

async fn spawn_mock_http_server(
    payload: Arc<StdRwLock<MockHttpResponse>>,
) -> (u16, tokio::task::JoinHandle<()>) {
    let listener = TokioTcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind mock http server");
    let port = listener.local_addr().unwrap().port();
    let task = tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let payload = Arc::clone(&payload);
            tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                let _ = stream.read(&mut buf).await;
                let (body, headers, status_line) = payload.read().unwrap().clone();
                let mut resp = format!("HTTP/1.1 {status_line}\r\n");
                for (k, v) in headers {
                    resp.push_str(&format!("{k}: {v}\r\n"));
                }
                resp.push_str(&format!(
                    "Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                ));
                let _ = stream.write_all(resp.as_bytes()).await;
                let _ = stream.shutdown().await;
            });
        }
    });
    (port, task)
}

#[tokio::test]
async fn live_dns_apply_probes_and_history_clear_work_with_running_engine() {
    let _engine_guard = ENGINE_TEST_LOCK.lock().await;
    let (_dir, sock, engine, server_task) = spawn_test_daemon(true, false).await;

    // While stopped, probes fail cleanly with engine-stopped.
    let (st, stopped_probe) = send_unix(
        &sock,
        Method::POST,
        "/ksu/probes",
        Some(json!({
            "id": 1,
            "proxy": "DIRECT",
            "kind": "http-get",
            "arg": "http://127.0.0.1:1/generate_204",
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        stopped_probe.to_string().contains("engine-stopped"),
        "expected engine-stopped probe error, got {stopped_probe}"
    );

    // Prepare local profile and system_proxy mode on ephemeral ports.
    let (_, status) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    let rev = status["revision"].as_u64().unwrap();
    let mixed_port = free_local_port();
    let tproxy_port = free_local_port();
    assert_ne!(mixed_port, tproxy_port);
    let (st, _) = send_unix(
        &sock,
        Method::PATCH,
        "/ksu/settings",
        Some(json!({
            "expectedRevision": rev,
            "mode": "system_proxy",
            "systemProxyAutoSet": false,
            "mixedPort": mixed_port,
            "tproxyPort": tproxy_port,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, added) = send_unix(
        &sock,
        Method::POST,
        "/ksu/profiles/local",
        Some(json!({
            "name": "DnsProbeTest",
            "yamlContent": MINIMAL_TEST_YAML,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let pid = added["id"].as_i64().unwrap();

    let (st, started) = send_unix(
        &sock,
        Method::POST,
        "/ksu/runtime/start",
        Some(json!({ "profileId": pid })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "start failed: {started}");

    // DNS status while running.
    let (st, dns_status) = send_unix(&sock, Method::GET, "/ksu/dns/status", None).await;
    assert_eq!(st, StatusCode::OK);
    let status_raw = dns_status["statusJson"]
        .as_str()
        .expect("statusJson should be present while running");
    let status_val: Value = serde_json::from_str(status_raw).expect("valid dns status JSON");
    assert_eq!(status_val["runningProfileId"], pid);

    // Invalid DNS settings rejected cleanly.
    let (st, bad_dns) = send_unix(
        &sock,
        Method::POST,
        "/ksu/dns/apply",
        Some(json!({
            "settingsJson": "{not-json",
            "selectedProfileId": pid,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(bad_dns["issue"], "INVALID_SETTINGS");

    // Valid custom direct DNS commits live and persists.
    let custom_dns = r#"{"version":1,"mode":"custom","upstreams":[{"transport":"udp","endpoint":"1.1.1.1:53","egress":"direct"}]}"#;
    let (st, applied_dns) = send_unix(
        &sock,
        Method::POST,
        "/ksu/dns/apply",
        Some(json!({
            "settingsJson": custom_dns,
            "selectedProfileId": pid,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "apply_dns failed: {applied_dns}");
    assert_eq!(applied_dns["outcome"], "applied");
    let (_, stale) = send_unix(
        &sock,
        Method::POST,
        "/ksu/dns/apply",
        Some(json!({
            "settingsJson": r#"{"version":1,"mode":"inherit"}"#,
            "selectedProfileId": pid,
            "expectedRunId":"retired",
        })),
    )
    .await;
    assert_eq!(stale["issue"], "PROFILE_CHANGED");
    assert_eq!(stale["outcome"], "rejected");
    assert!(
        applied_dns["issue"].is_null(),
        "expected null issue, got {applied_dns}"
    );

    let (st, saved_dns) = send_unix(&sock, Method::GET, "/ksu/dns/settings", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(saved_dns["settingsJson"], custom_dns);
    assert_eq!(saved_dns["invalid"], false);

    let (st, updated_dns_status) = send_unix(&sock, Method::GET, "/ksu/dns/status", None).await;
    assert_eq!(st, StatusCode::OK);
    let updated_val: Value =
        serde_json::from_str(updated_dns_status["statusJson"].as_str().unwrap()).unwrap();
    let primaries = updated_val["primary"].as_array().unwrap();
    assert!(
        primaries
            .iter()
            .any(|v| v.as_str().is_some_and(|s| s.contains("1.1.1.1"))),
        "expected 1.1.1.1 in dns primary list, got {updated_val}"
    );

    // Unknown probe kind & pre-cancelled probe.
    let (st, unknown_probe) = send_unix(
        &sock,
        Method::POST,
        "/ksu/probes",
        Some(json!({
            "id": 998,
            "proxy": "DIRECT",
            "kind": "not-a-kind",
            "arg": "",
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        unknown_probe.to_string().contains("bad-request"),
        "expected bad-request, got {unknown_probe}"
    );

    let (st, cancel_resp) = send_unix(&sock, Method::DELETE, "/ksu/probes/999", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(cancel_resp["ok"], true);

    let (st, cancelled_probe) = send_unix(
        &sock,
        Method::POST,
        "/ksu/probes",
        Some(json!({
            "id": 999,
            "proxy": "DIRECT",
            "kind": "http-get",
            "arg": "http://127.0.0.1:1/generate_204",
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        cancelled_probe.to_string().contains("cancelled"),
        "expected cancelled, got {cancelled_probe}"
    );

    // Live HTTP 204 probe against a local mock server.
    let probe_payload = Arc::new(StdRwLock::new((
        String::new(),
        Vec::new(),
        "204 No Content",
    )));
    let (probe_port, probe_server) = spawn_mock_http_server(probe_payload).await;
    let (st, http_probe) = send_unix(
        &sock,
        Method::POST,
        "/ksu/probes",
        Some(json!({
            "id": 1001,
            "proxy": "DIRECT",
            "kind": "http-get",
            "arg": format!("http://127.0.0.1:{probe_port}/generate_204"),
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(
        http_probe["status"], 204,
        "expected HTTP 204 probe result, got {http_probe}"
    );
    probe_server.abort();

    // Traffic ledger clear, daily traffic, and diagnostics clear.
    let (st, ledger_clr) = send_unix(&sock, Method::DELETE, "/ksu/traffic/ledger", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(ledger_clr["ok"], true);

    let (st, daily) = send_unix(&sock, Method::GET, "/ksu/traffic/daily", None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(daily["today"]["tx"].is_u64());
    assert!(daily["thisMonth"]["rx"].is_u64());

    let (st, diag_clr) = send_unix(&sock, Method::DELETE, "/ksu/diagnostics", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(diag_clr["ok"], true);

    engine.stop().await;
    server_task.abort();
}

#[tokio::test]
async fn subscription_fetch_refresh_and_cli_subcommands_work() {
    let (_dir, sock, _engine, server_task) = spawn_test_daemon(true, false).await;

    let sub_state = Arc::new(StdRwLock::new((
        MINIMAL_TEST_YAML.to_owned(),
        vec![(
            "Subscription-Userinfo".to_owned(),
            "upload=100; download=200; total=1000; expire=1893456000".to_owned(),
        )],
        "200 OK",
    )));
    let (sub_port, sub_server) = spawn_mock_http_server(Arc::clone(&sub_state)).await;
    let sub_url = format!("http://127.0.0.1:{sub_port}/sub.yaml");

    let (st, rejected) = send_unix(&sock, Method::POST, "/ksu/profiles/subscription", Some(json!({
        "name":"invalid","url":"bad://USER_SECRET:PASS_SECRET@host/PATH_SECRET?token=QUERY_SECRET"
    }))).await;
    assert_eq!(st, StatusCode::BAD_GATEWAY);
    assert_eq!(rejected["error"], "subscription_fetch_failed");
    assert!(!rejected.to_string().contains("SECRET"));

    // 1. Add subscription & verify Subscription-Userinfo parsing.
    let (st, added) = send_unix(
        &sock,
        Method::POST,
        "/ksu/profiles/subscription",
        Some(json!({
            "name": "MockSub",
            "url": sub_url,
            "autoUpdate": false,
            "updateIntervalHours": 12,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "add subscription failed: {added}");
    let pid = added["id"].as_i64().unwrap();
    assert_eq!(added["userInfo"]["upload"], 100);
    assert_eq!(added["userInfo"]["download"], 200);
    assert_eq!(added["userInfo"]["total"], 1000);
    assert_eq!(added["userInfo"]["expire"], 1_893_456_000);
    assert_eq!(added["yamlContent"], MINIMAL_TEST_YAML);

    // 2. Refresh updates YAML when upstream payload changes.
    let updated_yaml = format!("{MINIMAL_TEST_YAML}\n# refreshed\n");
    {
        let mut w = sub_state.write().unwrap();
        w.0 = updated_yaml.clone();
    }
    let (st, refreshed) = send_unix(
        &sock,
        Method::POST,
        &format!("/ksu/profiles/{pid}/refresh"),
        Some(json!({})),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "refresh failed: {refreshed}");
    assert_eq!(refreshed["result"], "Updated");
    assert_eq!(refreshed["outcome"], "saved");
    assert_eq!(refreshed["profile"]["yamlContent"], updated_yaml);

    // 3. Edit locally, then refresh with onlyIfUnedited=true skips overwrite.
    let edited_yaml = format!("{updated_yaml}\n# local edit\n");
    let (st, edited) = send_unix(
        &sock,
        Method::PUT,
        &format!("/ksu/profiles/{pid}/yaml"),
        Some(json!({ "yamlContent": edited_yaml })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(!edited["yamlBackup"].as_str().unwrap().is_empty());

    let (st, skipped) = send_unix(
        &sock,
        Method::POST,
        &format!("/ksu/profiles/{pid}/refresh"),
        Some(json!({ "onlyIfUnedited": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(skipped["result"], "Skipped");
    assert_eq!(skipped["outcome"], "skipped");
    assert_eq!(skipped["profile"]["yamlContent"], edited_yaml);

    // 4. CLI subcommands over the live Unix socket.
    run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Ping,
    })
    .await
    .expect("cli ping");
    run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Status { json: true },
    })
    .await
    .expect("cli status --json");
    run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Status { json: false },
    })
    .await
    .expect("cli status");
    run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Profiles,
    })
    .await
    .expect("cli profiles");
    run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Mode {
            mode: "system_proxy".into(),
        },
    })
    .await
    .expect("cli mode system_proxy");
    let (_, after_mode) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    assert_eq!(after_mode["settings"]["mode"], "system_proxy");

    let err = run_cli(CliArgs {
        socket: sock.clone(),
        command: CliCommand::Mode {
            mode: "invalid_mode".into(),
        },
    })
    .await;
    assert!(err.is_err(), "expected invalid_mode error");

    sub_server.abort();
    server_task.abort();
}

#[tokio::test]
async fn port_conflict_reports_409_port_in_use_without_killing_owner_or_mutating_state() {
    let _engine_guard = ENGINE_TEST_LOCK.lock().await;
    let (dir, sock, _engine, server_task) = spawn_test_daemon(true, false).await;

    // Cold start must default startOnBoot=false and create no owned_network.json.
    let (st, status) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(status["settings"]["startOnBoot"], false);
    assert!(!dir.path().join("state/owned_network.json").exists());
    let rev = status["revision"].as_u64().unwrap();

    // Hold a real local port simulating standard MeowZ VPN occupying 7890.
    let occupied = TokioTcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind occupied port");
    let occupied_port = occupied.local_addr().unwrap().port();
    let tproxy_port = free_local_port();
    assert_ne!(occupied_port, tproxy_port);

    let (st, _) = send_unix(
        &sock,
        Method::PATCH,
        "/ksu/settings",
        Some(json!({
            "expectedRevision": rev,
            "mode": "system_proxy",
            "systemProxyAutoSet": true,
            "mixedPort": occupied_port,
            "tproxyPort": tproxy_port,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, added) = send_unix(
        &sock,
        Method::POST,
        "/ksu/profiles/local",
        Some(json!({
            "name": "PortConflictTest",
            "yamlContent": MINIMAL_TEST_YAML,
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let pid = added["id"].as_i64().unwrap();

    let (st, err_body) = send_unix(
        &sock,
        Method::POST,
        "/ksu/runtime/start",
        Some(json!({ "profileId": pid })),
    )
    .await;
    assert_eq!(st, StatusCode::CONFLICT, "expected 409, got {err_body}");
    assert_eq!(err_body["error"], "port_in_use");
    assert_eq!(err_body["code"], "port_in_use");
    assert!(
        err_body["message"]
            .as_str()
            .is_some_and(|m| m.contains(&occupied_port.to_string())),
        "expected error message to name port {occupied_port}, got {err_body}"
    );

    let (_, after) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    assert_eq!(after["runtime"]["state"], "stopped");
    assert_eq!(after["runtime"]["lastErrorCode"], "port_in_use");
    assert!(
        !dir.path().join("state/owned_network.json").exists(),
        "failed pre-flight port check must not record owned network state"
    );

    // Foreign listener must remain alive and accept new connections.
    let accept_task = tokio::spawn(async move { occupied.accept().await.map(|_| ()) });
    let client_conn = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        tokio::net::TcpStream::connect(("127.0.0.1", occupied_port)),
    )
    .await
    .expect("connect timeout")
    .expect("foreign listener should remain alive");
    drop(client_conn);
    accept_task.await.unwrap().expect("foreign accept failed");

    server_task.abort();
}

#[tokio::test]
async fn failed_selection_stale_edit_and_unreadable_daily_history_are_visible() {
    let _guard = ENGINE_TEST_LOCK.lock().await;
    let (dir, sock, engine, server_task) = spawn_test_daemon(true, false).await;
    let (status, _) = send_unix(
        &sock,
        Method::PATCH,
        "/ksu/settings",
        Some(json!({
            "mode": "system_proxy", "systemProxyAutoSet": false,
            "mixedPort": free_local_port(), "tproxyPort": free_local_port()
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let a = engine
        .store
        .add_profile(
            "A".into(),
            String::new(),
            MINIMAL_TEST_YAML.into(),
            Default::default(),
            false,
            24,
        )
        .unwrap();
    let b = engine
        .store
        .add_profile(
            "B".into(),
            String::new(),
            "rules: [invalid".into(),
            Default::default(),
            false,
            24,
        )
        .unwrap();
    // A reserved built-in name passes YAML parsing but fails engine construction.
    let invalid_group = MINIMAL_TEST_YAML.replace("name: PROXY", "name: DIRECT");
    assert!(meowz_config::parse_raw_yaml(&invalid_group).is_ok());
    let c = engine
        .store
        .add_profile(
            "C".into(),
            String::new(),
            invalid_group,
            Default::default(),
            false,
            24,
        )
        .unwrap();
    let active = engine.start(Some(a.id)).await.unwrap();
    for id in [b.id, c.id] {
        let (status, _) = send_unix(
            &sock,
            Method::POST,
            &format!("/ksu/profiles/{id}/select"),
            None,
        )
        .await;
        assert!(!status.is_success());
        let after = engine.status();
        assert_eq!(after.runtime.run_id, active.runtime.run_id);
        assert_eq!(after.runtime.profile_id, Some(a.id));
        assert_eq!(after.selected_profile_id, Some(a.id));
    }
    // Sending both editor versions exceeds Axum's default body limit. A stale
    // edit still has to reach the revision check without disturbing the run.
    let padding = "x".repeat(2 * 1024 * 1024);
    let (status, _) = send_unix(
        &sock,
        Method::PUT,
        &format!("/ksu/profiles/{}/yaml", a.id),
        Some(json!({
            "yamlContent": format!("{MINIMAL_TEST_YAML}\n# new {padding}"),
            "expectedYaml": format!("{MINIMAL_TEST_YAML}\n# old {padding}"),
        })),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(engine.status().runtime.run_id, active.runtime.run_id);
    // The scheduled and interactive paths enter the same activation method
    // after fetching. Each must update the actual run and committed document.
    engine.set_auto_update(a.id, true, 24).await.unwrap();
    for scheduled in [true, false] {
        let before = engine.status().runtime.run_id;
        let source = engine.store.get_profile(a.id).unwrap().unwrap();
        let yaml = format!("{MINIMAL_TEST_YAML}\n# scheduled={scheduled}");
        let refreshed = engine
            .refresh_profile(&source, &yaml, Default::default(), scheduled)
            .await
            .unwrap();
        assert_eq!(refreshed.outcome, "applied");
        assert_ne!(engine.status().runtime.run_id, before);
        let reopened = Store::open(dir.path())
            .unwrap()
            .get_selected_profile()
            .unwrap()
            .unwrap();
        assert_eq!(reopened.id, a.id);
        assert_eq!(reopened.yaml_content, yaml);
        assert!(!reopened.applied_yaml.is_empty());
    }
    let path = dir.path().join("state/daily_traffic.json");
    std::fs::write(&path, "malformed").unwrap();
    let (status, error) = send_unix(&sock, Method::GET, "/ksu/traffic/daily", None).await;
    assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
    assert_eq!(error["error"], "traffic_read_failed");
    engine.stop().await;
    server_task.abort();
}

// Exercise the actual binary, including the stages before the router exists.
// Each child sees only this fixture's data and a local Unix control socket.
// The default settings leave the proxy engine stopped.
mod daemon_process {
    use super::{current_uid, Store, Value};
    use std::fs;
    use std::io::Read;
    use std::os::unix::fs::{FileTypeExt, MetadataExt, OpenOptionsExt};
    use std::path::{Path, PathBuf};
    use std::process::{Child, Command, ExitStatus, Stdio};
    use std::time::{Duration, Instant};

    struct ChildGuard(Child);

    impl Drop for ChildGuard {
        fn drop(&mut self) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }

    impl ChildGuard {
        fn wait(&mut self) -> ExitStatus {
            let deadline = Instant::now() + Duration::from_secs(15);
            loop {
                if let Some(exit) = self.0.try_wait().unwrap() {
                    return exit;
                }
                assert!(Instant::now() < deadline, "child did not exit");
                std::thread::sleep(Duration::from_millis(20));
            }
        }

        fn terminate(mut self) {
            // SAFETY: this is our own unreaped child, never a PID read from disk.
            assert_eq!(
                unsafe { libc::kill(self.0.id() as libc::pid_t, libc::SIGTERM) },
                0
            );
            assert!(self.wait().success(), "graceful shutdown failed");
        }
    }

    struct Fixture {
        dir: tempfile::TempDir,
        socket: PathBuf,
    }

    impl Fixture {
        fn new() -> Self {
            let dir = tempfile::tempdir().unwrap();
            let store = Store::open(dir.path()).unwrap();
            fs::write(
                store.config_path(),
                format!("allowed_app_uids = [{}]\n", current_uid()),
            )
            .unwrap();
            let socket = dir.path().join("control/owned.sock");
            Self { dir, socket }
        }

        fn command(&self) -> Command {
            let mut cmd = Command::new(env!("CARGO_BIN_EXE_meowz-daemon"));
            // An empty PATH prevents touching host tooling even if installed.
            cmd.env("PATH", self.dir.path())
                .env("TOKIO_WORKER_THREADS", "1")
                .env("MEOWZ_DATA_DIR", self.dir.path())
                .env("MEOWZ_SOCKET", &self.socket);
            cmd
        }

        fn failed(&self, args: &[&str]) -> String {
            // Bound the wait in case a broken lock lets "serve" start.
            let mut child = ChildGuard(
                self.command()
                    .args(args)
                    .stdout(Stdio::null())
                    .stderr(Stdio::piped())
                    .spawn()
                    .unwrap(),
            );
            let exit = child.wait();
            let mut error = String::new();
            child
                .0
                .stderr
                .take()
                .unwrap()
                .read_to_string(&mut error)
                .unwrap();
            assert!(!exit.success(), "{args:?} unexpectedly succeeded");
            error
        }

        fn status(&self) -> Option<Value> {
            let result = self
                .command()
                .args(["cli", "status", "--json"])
                .output()
                .unwrap();
            result
                .status
                .success()
                .then(|| serde_json::from_slice(&result.stdout).unwrap())
        }

        fn serve(&self) -> ChildGuard {
            self.serve_args(&["serve"])
        }

        fn serve_args(&self, args: &[&str]) -> ChildGuard {
            let mut child = ChildGuard(
                self.command()
                    .args(args)
                    .stdout(Stdio::null())
                    .spawn()
                    .unwrap(),
            );
            let deadline = Instant::now() + Duration::from_secs(30);
            // A pathname may be left by an abrupt exit. Only a status response
            // from the new PID demonstrates successful startup.
            loop {
                assert!(
                    child.0.try_wait().unwrap().is_none(),
                    "daemon failed before status"
                );
                if let Some(status) = self.status() {
                    assert_eq!(status["pid"], child.0.id());
                    assert_eq!(status["runtime"]["state"], "stopped");
                    return child;
                }
                assert!(Instant::now() < deadline, "daemon did not answer status");
                std::thread::sleep(Duration::from_millis(25));
            }
        }
    }

    fn identity(path: &Path) -> (u64, u64) {
        let m = fs::symlink_metadata(path).unwrap();
        (m.dev(), m.ino())
    }

    #[test]
    fn du_private_readiness_follows_label_signal_and_owned_daemon_exit() {
        let f = Fixture::new();
        let ready = f.dir.path().join("du-ready.sock");
        let native = f.serve();
        assert!(
            !ready.exists(),
            "standalone must never publish DU readiness"
        );
        native.terminate();

        // Host defaults intentionally disable SELinux; the managed invocation
        // requires explicit true policy. Linux fixture peers intentionally
        // lack production Android SELinux domains; use socket inode and
        // SO_PEERCRED to establish daemon identity, not a business RPC.
        let cfg = Store::open(f.dir.path()).unwrap().config_path();
        fs::write(
            &cfg,
            format!(
                "allowed_app_uids = [{}]\nenforce_selinux = true\n",
                current_uid()
            ),
        )
        .unwrap();
        let mut live = ChildGuard(
            f.command()
                .args(["serve", "--du-managed"])
                .stdout(Stdio::null())
                .spawn()
                .unwrap(),
        );
        let deadline = Instant::now() + Duration::from_secs(30);
        loop {
            assert!(
                live.0.try_wait().unwrap().is_none(),
                "managed daemon exited"
            );
            if std::os::unix::net::UnixStream::connect(&f.socket).is_ok() {
                break;
            }
            assert!(Instant::now() < deadline, "business listener missing");
            std::thread::sleep(Duration::from_millis(25));
        }
        assert!(!ready.exists(), "business socket alone is not DU readiness");
        // Only the fixture's own unreaped child is signalled. In production
        // the signed wrapper sends this after the verified business UDS label.
        assert_eq!(
            unsafe { libc::kill(live.0.id() as libc::pid_t, libc::SIGUSR1) },
            0
        );
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Ok(peer) = std::os::unix::net::UnixStream::connect(&ready) {
                use std::os::fd::AsRawFd;
                let mut cred = libc::ucred {
                    pid: 0,
                    uid: 0,
                    gid: 0,
                };
                let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
                // SAFETY: valid connected fd, writable credentials and length.
                assert_eq!(
                    unsafe {
                        libc::getsockopt(
                            peer.as_raw_fd(),
                            libc::SOL_SOCKET,
                            libc::SO_PEERCRED,
                            (&mut cred as *mut libc::ucred).cast(),
                            &mut len,
                        )
                    },
                    0
                );
                assert_eq!(cred.pid as u32, live.0.id());
                assert_eq!(cred.uid, current_uid());
                break;
            }
            assert!(
                Instant::now() < deadline,
                "private readiness endpoint missing"
            );
            std::thread::sleep(Duration::from_millis(20));
        }
        assert_eq!(fs::symlink_metadata(&ready).unwrap().mode() & 0o777, 0o600);
        live.terminate();
        assert!(!ready.exists());
        assert!(!f.socket.exists());
    }

    #[test]
    fn competing_processes_cannot_take_over_or_clean_a_live_daemon() {
        let f = Fixture::new();
        let lock = f.dir.path().join("daemon.lock");
        fs::write(&lock, b"prior contents").unwrap();
        let original = identity(&lock);
        let live = f.serve();
        let state = f.dir.path().join("state/owned_network.json");
        fs::write(&state, "malformed").unwrap();
        for args in [vec!["serve"], vec!["cli", "cleanup"]] {
            let error = f.failed(&args);
            assert!(error.contains("already holds"), "{error}");
            assert_eq!(f.status().unwrap()["pid"], live.0.id());
            assert_eq!(fs::read_to_string(&state).unwrap(), "malformed");
        }
        fs::remove_file(state).unwrap();
        live.terminate();
        assert!(!f.socket.exists());
        assert!(f
            .command()
            .args(["cli", "cleanup"])
            .status()
            .unwrap()
            .success());
        assert_eq!(identity(&lock), original);

        let mut crashed = f.serve();
        crashed.0.kill().unwrap();
        assert!(!crashed.wait().success());
        assert!(fs::symlink_metadata(&f.socket)
            .unwrap()
            .file_type()
            .is_socket());
        f.serve().terminate();
        assert!(!f.socket.exists());
        assert_eq!(identity(&lock), original);
        assert_eq!(fs::read(lock).unwrap(), b"prior contents");
    }

    #[test]
    fn socket_replacement_is_preserved_on_shutdown_and_failed_bind() {
        use std::os::unix::net::UnixListener;
        let f = Fixture::new();
        let live = f.serve();
        fs::remove_file(&f.socket).unwrap();
        let replacement = UnixListener::bind(&f.socket).unwrap();
        let other = identity(&f.socket);
        live.terminate();
        assert_eq!(identity(&f.socket), other);
        let error = f.failed(&["serve"]);
        assert!(
            error.contains("bind daemon control socket") && error.contains("socket is live"),
            "{error}"
        );
        assert_eq!(identity(&f.socket), other);
        drop(replacement);
        fs::remove_file(&f.socket).unwrap();
        fs::write(&f.socket, b"another owner").unwrap();
        let error = f.failed(&["serve"]);
        assert!(error.contains("refusing non-socket"), "{error}");
        assert_eq!(fs::read(&f.socket).unwrap(), b"another owner");
    }

    #[test]
    fn held_or_torn_journal_blocks_engine_but_keeps_control_and_survives_cleanup() {
        let f = Fixture::new();
        let boot = fs::read_to_string("/proc/sys/kernel/random/boot_id").unwrap();
        let journal = f
            .dir
            .path()
            .join(format!("state/tproxy-{}.journal", boot.trim()));
        let holder = fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(&journal)
            .unwrap();
        let original = identity(&journal);
        meowz_common::fs_util::try_lock_exclusive(&holder).unwrap();
        let check = |contents: &[u8]| {
            let mut child = f.serve();
            let status = f.status().unwrap();
            assert_eq!(status["runtime"]["startupPhase"], "recovery_blocked");
            assert_eq!(status["runtime"]["lastErrorCode"], "recovery_blocked");
            assert!(f.socket.exists());
            // SAFETY: this is the fixture's own unreaped child.
            assert_eq!(
                unsafe { libc::kill(child.0.id() as libc::pid_t, libc::SIGTERM) },
                0
            );
            assert!(
                !child.wait().success(),
                "cannot acknowledge unverified cleanup"
            );
            assert!(!f.socket.exists());
            let error = f.failed(&["cli", "cleanup"]);
            assert!(error.contains("TPROXY"), "{error}");
            assert_eq!(identity(&journal), original);
            assert_eq!(fs::read(&journal).unwrap(), contents);
        };
        check(b"");
        drop(holder);
        f.serve().terminate();
        assert_eq!(identity(&journal), original);
        fs::write(&journal, b"torn").unwrap();
        check(b"torn");
    }
}
