use std::collections::HashSet;
use std::net::TcpListener;
use std::sync::Arc;

use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::{Method, Request, StatusCode};
use hyper_util::rt::TokioIo;
use ksu_daemon::android_net::PackageUidCache;
use ksu_daemon::http_api::build_router;
use ksu_daemon::peer_auth::{PeerAuthConfig, PeerAuthUnixListener, PeerIdentity};
use ksu_daemon::runtime::EngineManager;
use ksu_daemon::storage::{DaemonConfig, Store};
use meowz_common::traffic_ledger;
use parking_lot::RwLock;
use serde_json::{json, Value};
use tokio::net::UnixStream;

const MINIMAL_TEST_YAML: &str = r#"
mode: rule
log-level: info
allow-lan: false
dns:
  enable: false
proxies: []
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - DIRECT
rules:
  - MATCH,PROXY
"#;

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

async fn spawn_test_daemon() -> (
    tempfile::TempDir,
    std::path::PathBuf,
    Arc<EngineManager>,
    tokio::task::JoinHandle<()>,
) {
    let dir = tempfile::tempdir().unwrap();
    let sock = dir.path().join("meowz.sock");
    let store = Arc::new(Store::open(dir.path()).unwrap());
    let cfg = Arc::new(DaemonConfig {
        allow_app_manage: true,
        enforce_selinux: false,
        socket_path: sock.to_string_lossy().into_owned(),
        ..Default::default()
    });
    let packages = Arc::new(PackageUidCache::new(
        dir.path().join("missing-packages.list"),
    ));
    let engine = EngineManager::new(Arc::clone(&store), Arc::clone(&cfg), Arc::clone(&packages));

    let mut extra_root_uids = HashSet::new();
    extra_root_uids.insert(current_uid());
    let auth = PeerAuthConfig {
        allow_app_manage: true,
        enforce_selinux: false,
        allowed_packages: Arc::new(Vec::new()),
        allowed_uids: Arc::new(RwLock::new(HashSet::new())),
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
async fn lock_contention_surfaces_init_errors_and_fault_events() {
    let (dir, sock, engine, server_task) = spawn_test_daemon().await;
    let home = dir.path().join("home");
    let traffic_dir = home.join(traffic_ledger::DIR_NAME);
    std::fs::create_dir_all(&traffic_dir).unwrap();
    std::fs::create_dir_all(home.join("logbook")).unwrap();

    // Seed an earlier session so a failed clear must preserve actual history.
    let day = traffic_ledger::today();
    let history = traffic_ledger::Query {
        from: day - 1,
        to: day + 1,
        policy: Some("saved-policy".into()),
        ..Default::default()
    };
    traffic_ledger::install(&traffic_dir, Default::default()).unwrap();
    traffic_ledger::add(
        &"".into(),
        &"".into(),
        &traffic_ledger::Route::from("saved-policy"),
        17,
        51,
        1,
    );
    traffic_ledger::uninstall();

    let traffic_lock = std::fs::OpenOptions::new()
        .write(true)
        .open(traffic_dir.join("traffic.lock"))
        .unwrap();
    let logbook_lock = std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(home.join("logbook/logbook.lock"))
        .unwrap();
    meowz_common::fs_util::try_lock_exclusive(&traffic_lock).expect("hold traffic.lock");
    meowz_common::fs_util::try_lock_exclusive(&logbook_lock).expect("hold logbook.lock");

    let mixed_port = free_local_port();
    let tproxy_port = free_local_port();
    let (_, status) = send_unix(&sock, Method::GET, "/ksu/status", None).await;
    let rev = status["revision"].as_u64().unwrap();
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
            "name": "LockedDbTest",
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

    let today = traffic_ledger::date_of_day(day);
    let (st, ksu_ledger) = send_unix(
        &sock,
        Method::GET,
        &format!("/ksu/traffic/ledger?from={today}&to={today}&by=host"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        ksu_ledger["error"]
            .as_str()
            .is_some_and(|e| e.contains("another meowz process")),
        "expected /ksu/traffic/ledger error, got {ksu_ledger}"
    );

    let (st, clash_ledger) = send_unix(&sock, Method::GET, "/traffic/ledger", None).await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert!(
        clash_ledger["message"]
            .as_str()
            .is_some_and(|e| e.contains("another meowz process")),
        "expected /traffic/ledger 503 error, got {clash_ledger}"
    );

    let (st, cleared) = send_unix(&sock, Method::DELETE, "/ksu/traffic/ledger", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(cleared["ok"], false);
    let (st, _) = send_unix(&sock, Method::DELETE, "/traffic/ledger", None).await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    let saved = traffic_ledger::read(&traffic_dir, &history).unwrap();
    assert_eq!((saved.upload, saved.download), (17, 51));

    let (st, ksu_lb) = send_unix(&sock, Method::GET, "/ksu/logbook?limit=10", None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        ksu_lb["error"]
            .as_str()
            .is_some_and(|e| e.contains("another meowz process")),
        "expected /ksu/logbook error, got {ksu_lb}"
    );

    let (st, clash_lb) = send_unix(&sock, Method::GET, "/logbook", None).await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert!(
        clash_lb["message"]
            .as_str()
            .is_some_and(|e| e.contains("another meowz process")),
        "expected /logbook 503 error, got {clash_lb}"
    );

    let (_, diag) = send_unix(&sock, Method::GET, "/ksu/diagnostics", None).await;
    let events = diag["events"].as_array().unwrap();
    assert!(
        events
            .iter()
            .any(|e| e["kind"] == "TRAFFIC_LEDGER_INIT_FAILED"),
        "expected TRAFFIC_LEDGER_INIT_FAILED fault: {diag}"
    );
    assert!(
        events.iter().any(|e| e["kind"] == "LOGBOOK_INIT_FAILED"),
        "expected LOGBOOK_INIT_FAILED fault: {diag}"
    );

    engine.stop().await;
    drop(traffic_lock);
    drop(logbook_lock);

    let (st, cleared) = send_unix(&sock, Method::DELETE, "/ksu/traffic/ledger", None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(cleared["ok"], true);
    assert!(traffic_ledger::read(&traffic_dir, &history)
        .unwrap()
        .rows
        .is_empty());

    // The offline KSU reader and the running engine must return the same
    // page. Make bytes and recency disagree so sorting a top-N slice fails.
    let (st, restarted) = send_unix(
        &sock,
        Method::POST,
        "/ksu/runtime/start",
        Some(json!({ "profileId": pid })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "restart failed: {restarted}");
    let start = i64::from(day) * 86_400_000;
    let app = "org.example.browser".into();
    let route = traffic_ledger::Route::from("DIRECT");
    for (host, bytes, seen) in [
        ("heavy.test", 500, None),
        ("earlier.test", 20, Some(start + 100)),
        ("recent.test", 1, Some(start + 200)),
    ] {
        traffic_ledger::mark().add_at(&host.into(), &app, &route, bytes, 0, 1, seen);
    }
    let query = format!(
        "from={}&to={}&by=host&app=org.example.browser&sort=lastSeen&order=desc&limit=1&offset=1",
        traffic_ledger::date_of_day(day - 1),
        traffic_ledger::date_of_day(day + 1)
    );
    let (st, live) = send_unix(
        &sock,
        Method::GET,
        &format!("/traffic/ledger?{query}"),
        None,
    )
    .await;
    engine.stop().await;
    assert_eq!(st, StatusCode::OK, "{live}");
    let (st, offline) = send_unix(
        &sock,
        Method::GET,
        &format!("/ksu/traffic/ledger?{query}"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK, "{offline}");
    for page in [&live, &offline] {
        assert_eq!(page["totalRows"], 3, "{page}");
        assert_eq!(page["offset"], 1);
        assert_eq!(page["upload"], 521);
        assert_eq!(page["requests"], 3);
        assert_eq!(page["rows"].as_array().unwrap().len(), 1);
        assert_eq!(page["rows"][0]["name"], "earlier.test");
        assert_eq!(page["rows"][0]["lastSeen"], start + 100);
    }
    server_task.abort();
}
