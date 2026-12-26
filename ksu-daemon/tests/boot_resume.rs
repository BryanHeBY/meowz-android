//! Real engine, synthetic PackageManager table, ephemeral loopback listener.
//! No device, routing, firewall or public subscription endpoint is involved.
use ksu_daemon::{
    android_net::PackageUidCache,
    protocol::{KsuPerAppDto, KsuServiceState, KsuSettingsPatch},
    runtime::EngineManager,
    storage::{DaemonConfig, Store},
};
use std::{sync::Arc, time::Duration};

#[tokio::test]
async fn three_cold_starts_follow_package_availability_and_stop_cancels_sleep() {
    for cycle in 0..4 {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        store
            .patch_settings(KsuSettingsPatch {
                start_on_boot: Some(true),
                mode: Some("system_proxy".into()),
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
        if cycle == 3 {
            mgr.stop().await;
        }
        std::fs::write(table, "test.package 12345\n").unwrap();
        if cycle == 3 {
            tokio::time::sleep(Duration::from_millis(2200)).await;
            assert_eq!(mgr.status().runtime.state, KsuServiceState::Stopped);
            assert!(mgr.status().runtime.startup_phase.is_empty());
            mgr.start(None).await.unwrap();
        }
        tokio::time::timeout(Duration::from_secs(6), async {
            while !mgr.is_running() {
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        })
        .await
        .unwrap();
        let ready = mgr.status().runtime;
        assert!(ready.last_error_code.is_none() && ready.startup_phase.is_empty());
        assert_eq!(ready.run_id, mgr.start(None).await.unwrap().runtime.run_id);
        assert_eq!(mgr.stop().await.runtime.state, KsuServiceState::Stopped);
    }
}
