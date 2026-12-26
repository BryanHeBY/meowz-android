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
use parking_lot::RwLock;
use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener as TokioTcpListener, UnixStream};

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
async fn engine_creates_ledger_and_logbook_dbs_and_retains_all_groupings() {
    let (dir, sock, engine, server_task) = spawn_test_daemon().await;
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

    let origin = TokioTcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind mock origin");
    let origin_port = origin.local_addr().unwrap().port();
    let origin_task = tokio::spawn(async move {
        if let Ok((mut stream, _)) = origin.accept().await {
            let mut req_buf = [0u8; 1024];
            let _ = stream.read(&mut req_buf).await;
            let _ = stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                .await;
        }
    });

    let (st, added) = send_unix(
        &sock,
        Method::POST,
        "/ksu/profiles/local",
        Some(json!({
            "name": "LedgerDbTest",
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

    let mut proxy_conn = tokio::net::TcpStream::connect(("127.0.0.1", mixed_port))
        .await
        .expect("connect mixed_port");
    let http_req = format!(
        "GET http://127.0.0.1:{origin_port}/hello HTTP/1.1\r\nHost: 127.0.0.1:{origin_port}\r\nConnection: close\r\n\r\n"
    );
    proxy_conn.write_all(http_req.as_bytes()).await.unwrap();
    let mut resp_buf = Vec::new();
    proxy_conn.read_to_end(&mut resp_buf).await.unwrap();
    let resp_text = String::from_utf8_lossy(&resp_buf);
    assert!(
        resp_text.contains("200 OK") && resp_text.ends_with("ok"),
        "unexpected proxied response: {resp_text}"
    );
    origin_task.await.unwrap();

    let home = dir.path().join("home");
    assert!(
        home.join("traffic/traffic.db").exists(),
        "expected traffic.db to be created"
    );
    assert!(
        home.join("logbook/logbook.db").exists(),
        "expected logbook.db to be created"
    );

    let today = meowz_common::traffic_ledger::date_of_day(meowz_common::traffic_ledger::today());
    for by in ["host", "app", "policy", "interface"] {
        let path = format!("/ksu/traffic/ledger?from={today}&to={today}&by={by}");
        let (st, body) = send_unix(&sock, Method::GET, &path, None).await;
        assert_eq!(st, StatusCode::OK, "ledger by={by} failed: {body}");
        assert!(body["error"].is_null(), "ledger by={by} error: {body}");
        assert!(
            !body["rows"].as_array().unwrap().is_empty(),
            "expected recorded rows for by={by}, got {body}"
        );
    }

    let (st, _) = send_unix(&sock, Method::POST, "/ksu/runtime/stop", None).await;
    assert_eq!(st, StatusCode::OK);

    for by in ["host", "app", "policy", "interface"] {
        let path = format!("/ksu/traffic/ledger?from={today}&to={today}&by={by}");
        let (st, body) = send_unix(&sock, Method::GET, &path, None).await;
        assert_eq!(st, StatusCode::OK, "offline ledger by={by} failed: {body}");
        assert!(
            body["error"].is_null(),
            "offline ledger by={by} error: {body}"
        );
        assert!(
            !body["rows"].as_array().unwrap().is_empty(),
            "expected retained offline rows for by={by}, got {body}"
        );
    }
    let (st, lb) = send_unix(&sock, Method::GET, "/ksu/logbook?limit=10", None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(lb["error"].is_null(), "offline logbook error: {lb}");
    assert!(
        !lb["entries"].as_array().unwrap().is_empty(),
        "expected retained logbook entries after stop: {lb}"
    );

    engine.stop().await;
    server_task.abort();
}
