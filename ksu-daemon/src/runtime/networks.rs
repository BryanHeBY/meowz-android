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

    pub(super) async fn refresh_lan(&self, h: &mut RunningHandle, links: Vec<Interface>) -> bool {
        let families = h
            .tproxy_firewall
            .as_ref()
            .map(|fw| fw.active_backends())
            .unwrap_or_default();
        let ok = h
            .lan
            .refresh(
                self.store.data_dir(),
                &self.daemon_cfg,
                &h.bypass,
                families,
                links,
            )
            .await;
        *self.lan_rows.write() = h.lan.rows.clone();
        ok
    }

    pub fn watch_lan(self: &Arc<Self>, shutdown: CancellationToken) {
        let mgr = self.clone();
        tokio::spawn(async move {
            loop {
                let run = mgr.runtime_state.read().run_id.clone();
                let links = Self::sample_interfaces().await;
                *mgr.inventory.write() = links.clone();
                if let Some(id) = run {
                    mgr.refresh_running_lan(&id, links).await;
                }
                tokio::select! {
                    _=shutdown.cancelled()=>break,
                    _=tokio::time::sleep(Duration::from_secs(2))=>{}
                }
            }
        });
    }

    async fn refresh_running_lan(self: &Arc<Self>, id: &str, links: Vec<Interface>) {
        let Ok(_guard) = self.lifecycle_lock.try_lock() else {
            return;
        };
        let mut current = self.running.lock().await;
        let Some(h) = current.as_mut().filter(|h| h.run_id == id) else {
            return;
        };
        if !h.lan.settings.allow_lan && !h.lan.settings.forward_enabled {
            return;
        }
        let ok = self.refresh_lan(h, links).await;
        if !ok
            && h.lan
                .rows
                .iter()
                .any(|r| r.forward_error == "firewall_failed")
            && crate::lan::ingress::pending(self.store.data_dir())
        {
            drop(current);
            self.stop_locked().await;
            self.runtime_state
                .write()
                .failure(&StartIssue::Recovery.into());
        }
    }
}
