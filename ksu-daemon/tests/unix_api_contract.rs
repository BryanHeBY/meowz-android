use std::collections::HashSet;
use std::net::TcpListener;
use std::sync::Arc;

use futures_util::StreamExt;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::{Method, Request, StatusCode};
use hyper_util::rt::TokioIo;
use ksu_daemon::android_net::PackageUidCache;
use ksu_daemon::http_api::build_router;
use ksu_daemon::peer_auth::{PeerAuthConfig, PeerAuthUnixListener, PeerIdentity};
use ksu_daemon::runtime::EngineManager;
use ksu_daemon::storage::{DaemonConfig, Store};
use parking_lot::RwLock;
use serde_json::{json, Value};
use tokio::net::UnixStream;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;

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

        // Real WebSocket /traffic upgrade over Unix socket
        let ws_stream = UnixStream::connect(&sock).await.expect("connect ws unix");
        let ws_req = "ws://meowz.local/traffic".into_client_request().unwrap();
        let (mut ws, _) = tokio_tungstenite::client_async(ws_req, ws_stream)
            .await
            .expect("WS /traffic upgrade over unix socket");
        let frame = tokio::time::timeout(std::time::Duration::from_secs(5), ws.next())
            .await
            .expect("WS /traffic frame timeout")
            .expect("WS /traffic stream ended")
            .expect("WS /traffic frame error");
        let text = frame.into_text().expect("WS frame should be text");
        let sample: Value = serde_json::from_str(&text).expect("WS frame JSON");
        assert!(sample["up"].is_u64());
        assert!(sample["down"].is_u64());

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
