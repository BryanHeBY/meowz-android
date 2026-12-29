//! A discovery sample belongs to one generation. Samples observed during a
//! user transaction are discarded rather than queued behind a stop/restart.
use super::*;
use crate::lan::discovery::{discover, Interface};

impl EngineManager {
    pub(super) async fn sample_interfaces() -> Vec<Interface> {
        tokio::task::spawn_blocking(discover)
            .await
            .ok()
            .and_then(Result::ok)
            .unwrap_or_default()
    }

    pub(super) async fn refresh_lan(
        &self,
        h: &mut RunningHandle,
        links: Vec<Interface>,
    ) -> crate::lan::Refresh {
        let families = h
            .tproxy_firewall
            .as_ref()
            .map(|fw| fw.active_backends())
            .unwrap_or_default();
        let result = h
            .lan
            .refresh(
                self.store.data_dir(),
                &self.daemon_cfg,
                &h.bypass,
                families,
                links,
            )
            .await;
        if !result.withdrawal_pending {
            let mut applied = h.lan.settings.clone();
            // The LAN lease uses the installed port. Its policy comparison
            // still uses the saved settings value.
            applied.mixed_port = h.configured_mixed_port;
            *self.lan_rows.write() = LanReceipt {
                applied,
                rows: h.lan.rows.clone(),
            };
        }
        result
    }

    pub fn watch_lan(self: &Arc<Self>, shutdown: CancellationToken) {
        let mgr = self.clone();
        tokio::spawn(async move {
            loop {
                let run = mgr.runtime_state.read().run_id.clone();
                let revision = mgr.store.load_settings().ok().map(|s| s.revision);
                let links = Self::sample_interfaces().await;
                *mgr.inventory.write() = links.clone();
                if let (Some(id), Some(revision)) = (run, revision) {
                    mgr.refresh_running_lan(&id, revision, links).await;
                }
                tokio::select! {
                    _=shutdown.cancelled()=>break,
                    _=tokio::time::sleep(Duration::from_secs(2))=>{}
                }
            }
        });
    }

    async fn refresh_running_lan(self: &Arc<Self>, id: &str, revision: u64, links: Vec<Interface>) {
        let Ok(_guard) = self.lifecycle_lock.try_lock() else {
            return;
        };
        // An edit can complete while the netlink dump is in flight.
        if !self
            .store
            .load_settings()
            .is_ok_and(|s| s.revision == revision)
        {
            return;
        }
        let mut current = self.running.lock().await;
        let Some(h) = current.as_mut().filter(|h| h.run_id == id) else {
            return;
        };
        if !h.lan.settings.allow_lan && !h.lan.settings.forward_enabled {
            return;
        }
        if self.refresh_lan(h, links).await.withdrawal_pending {
            drop(current);
            self.stop_locked().await;
            self.runtime_state
                .write()
                .failure(&StartIssue::Recovery.into());
        }
    }
}
