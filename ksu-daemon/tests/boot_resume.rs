//! Real engine, synthetic PackageManager table, ephemeral loopback listener.
//! No device, routing, firewall or public subscription endpoint is involved.
use axum::{body::Body, http::Request};
use http_body_util::BodyExt;
use ksu_daemon::{
    android_net::PackageUidCache,
    protocol::{KsuPerAppDto, KsuServiceState, KsuSettingsPatch},
    runtime::EngineManager,
    storage::{DaemonConfig, Store},
};
use std::{sync::Arc, time::Duration};
use tower::ServiceExt;

fn assert_saved_global(mgr: &EngineManager, revision: u64) {
    let saved = mgr.store.load_settings().unwrap();
    assert_eq!(saved.revision, revision);
    assert_eq!(saved.settings.route_mode.as_deref(), Some("global"));
    let status = mgr.status();
    assert_eq!(status.revision, revision);
    assert_eq!(status.settings.route_mode.as_deref(), Some("global"));
}

async fn assert_effective_global(mgr: &EngineManager, revision: u64) {
    assert_saved_global(mgr, revision);
    // /configs reads the live tunnel, independently of settings.json and
    // of the subscription's own "mode: rule". No HTTP server is exposed.
    let router = mgr.active_clash_router.read().clone().unwrap();
    let req = Request::get("/configs")
        .header("host", "meowz.local")
        .body(Body::empty())
        .unwrap();
    let response = router.oneshot(req).await.unwrap();
    assert!(response.status().is_success());
    let body = response.into_body().collect().await.unwrap().to_bytes();
    let configs: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(configs["mode"], "global");
}

#[tokio::test]
async fn three_cold_starts_follow_package_availability_and_stop_cancels_sleep() {
    // Three autonomous cold starts, followed by a restart that recovers
    // and one that is immediately cancelled while its timer is pending.
    for cycle in 0..5 {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        let (stored, _) = store
            .patch_settings(KsuSettingsPatch {
                start_on_boot: Some(true),
                mode: Some("system_proxy".into()),
                route_mode: Some("global".into()),
                mixed_port: Some(port.into()),
                per_app: Some(KsuPerAppDto {
                    mode: "proxy".into(),
                    packages: vec!["test.package".into()],
                }),
                ..Default::default()
            })
            .unwrap();
        let p = store
            .add_profile(
                "Test".into(),
                "https://example.invalid/SECRET".into(),
                "mode: rule\nrules: [\"MATCH,DIRECT\"]\n".into(),
                Default::default(),
                false,
                24,
            )
            .unwrap();
        store.select_profile(p.id).unwrap();
        let table = dir.path().join("packages.list");
        let mgr = EngineManager::new(
            store,
            Arc::new(DaemonConfig::default()),
            Arc::new(PackageUidCache::new(&table)),
        );
        let revision = stored.revision;
        assert_saved_global(&mgr, revision);
        mgr.initialize();
        tokio::time::timeout(Duration::from_secs(2), async {
            while mgr.status().runtime.startup_phase != "retrying" {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        let status = mgr.status().runtime;
        assert_eq!(
            status.last_error_code.as_deref(),
            Some("packages_unavailable")
        );
        assert_eq!(status.retry_in_seconds, 2);
        assert!(!status.last_error.unwrap().contains("SECRET"));
        assert_saved_global(&mgr, revision);
        if cycle >= 3 {
            let retry = mgr.restart(None).await.unwrap().runtime;
            assert_eq!(retry.state, KsuServiceState::Connecting);
            assert_eq!(retry.startup_phase, "retrying");
            assert_eq!(retry.retry_in_seconds, 2);
            assert_saved_global(&mgr, revision);
        }
        if cycle == 4 {
            mgr.stop().await;
        }
        std::fs::write(table, "test.package 12345\n").unwrap();
        if cycle == 4 {
            tokio::time::sleep(Duration::from_millis(2200)).await;
            assert_eq!(mgr.status().runtime.state, KsuServiceState::Stopped);
            assert!(mgr.status().runtime.startup_phase.is_empty());
            assert_saved_global(&mgr, revision);
            mgr.start(None).await.unwrap();
        }
        tokio::time::timeout(Duration::from_secs(6), async {
            while !mgr.is_running() {
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        })
        .await
        .unwrap_or_else(|_| {
            let status = mgr.status().runtime;
            panic!(
                "cold start {cycle} did not connect: state={:?}, phase={:?}, error={:?}",
                status.state, status.startup_phase, status.last_error_code
            );
        });
        let ready = mgr.status().runtime;
        assert!(ready.last_error_code.is_none() && ready.startup_phase.is_empty());
        assert_effective_global(&mgr, revision).await;
        assert_eq!(ready.run_id, mgr.start(None).await.unwrap().runtime.run_id);
        assert_saved_global(&mgr, revision);
        if cycle == 0 {
            let restarted = mgr.restart(None).await.unwrap().runtime;
            assert_ne!(ready.run_id, restarted.run_id);
            assert_effective_global(&mgr, revision).await;
        }
        assert_eq!(mgr.stop().await.runtime.state, KsuServiceState::Stopped);
        assert_saved_global(&mgr, revision);
    }
}

#[tokio::test]
async fn restart_preserves_an_unverifiable_recovery_record_even_without_a_profile() {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(Store::open(dir.path()).unwrap());
    let path = dir.path().join("state/owned_network.json");
    std::fs::write(&path, b"{").unwrap();
    let mgr = EngineManager::new(
        store,
        Arc::new(DaemonConfig::default()),
        Arc::new(PackageUidCache::new(dir.path().join("packages.list"))),
    );
    mgr.initialize();
    assert!(mgr.restart(None).await.is_err());
    let status = mgr.status().runtime;
    assert_eq!(status.startup_phase, "recovery_blocked");
    assert_eq!(status.last_error_code.as_deref(), Some("recovery_blocked"));
    assert_eq!(std::fs::read(&path).unwrap(), b"{");
}
