//! Bounded cold-start recovery. The lifecycle mutex protects installation, not
//! sleep. A cancelled job must pass its own token check *under* that mutex.
use super::*;

const WINDOW: Duration = Duration::from_secs(90);

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub(crate) enum StartIssue {
    NetworkUnavailable,
    NetworkChanged,
    PackagesUnavailable,
    PackagesChanged,
    Recovery,
    Profile,
    Subscription,
    Firewall,
    Listener,
    GeoIp,
    Engine,
    Tun,
    SystemProxy,
    MixedRequired,
    Timeout,
}

impl StartIssue {
    pub(crate) fn code(self) -> &'static str {
        match self {
            Self::NetworkUnavailable => "network_unavailable",
            Self::NetworkChanged => "network_changed",
            Self::PackagesUnavailable => "packages_unavailable",
            Self::PackagesChanged => "packages_changed",
            Self::Recovery => "recovery_blocked",
            Self::Profile => "profile_invalid",
            Self::Subscription => "subscription_invalid",
            Self::Firewall => "firewall_failed",
            Self::Listener => "listener_failed",
            Self::GeoIp => "geoip_failed",
            Self::Engine => "engine_failed",
            Self::Tun => "tun_failed",
            Self::SystemProxy | Self::MixedRequired => "proxy_failed",
            Self::Timeout => "startup_timeout",
        }
    }

    fn transient(self) -> bool {
        matches!(
            self,
            Self::NetworkUnavailable
                | Self::NetworkChanged
                | Self::PackagesUnavailable
                | Self::PackagesChanged
        )
    }

    pub(super) fn profile(subscription: bool) -> Self {
        if subscription {
            Self::Subscription
        } else {
            Self::Profile
        }
    }
}

impl std::fmt::Display for StartIssue {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::NetworkUnavailable => "Network or route snapshot unavailable",
            Self::NetworkChanged => "Interfaces or routes changed during startup",
            Self::PackagesUnavailable => "Package mapping unavailable",
            Self::PackagesChanged => "Package mapping changed during startup",
            Self::Recovery => "Previous network state needs recovery",
            Self::Profile => "Profile configuration rejected",
            Self::Subscription => "Subscription configuration rejected",
            Self::Firewall => "Firewall installation failed",
            Self::Listener => "Listener setup failed",
            Self::GeoIp => "GeoIP database unavailable",
            Self::Engine => "Engine initialization failed",
            Self::Tun => "TUN setup failed",
            Self::SystemProxy => "System proxy setup failed",
            Self::MixedRequired => "System proxy mode requires a Mixed listener",
            Self::Timeout => "Startup retry window expired",
        })
    }
}
impl std::error::Error for StartIssue {}

// Never carry an arbitrary source chain across the RPC/log boundary. Only
// typed errors that contain no user configuration are safe to reconstruct.
pub(super) fn public_start_error(err: anyhow::Error, subscription: bool) -> anyhow::Error {
    if let Some(conflict) = err.downcast_ref::<PortConflictError>() {
        return conflict.clone().into();
    }
    let mut stage = err
        .downcast_ref::<StartIssue>()
        .copied()
        .unwrap_or(StartIssue::Engine);
    if stage == StartIssue::Profile {
        stage = StartIssue::profile(subscription);
    }
    stage.into()
}

#[derive(Clone, Default)]
pub(super) struct Progress {
    pub(super) phase: &'static str,
    pub(super) attempt: u32,
    pub(super) delay: u32,
}

impl RuntimeSnapshot {
    pub(super) fn failure(&mut self, err: &anyhow::Error) {
        self.state = KsuServiceState::Stopped;
        self.run_id = None;
        self.actual_mode = None;
        self.actual_firewall_v4 = None;
        self.actual_firewall_v6 = None;
        self.tun_addresses = None;
        self.system_proxy_applied = false;
        let stage = err.downcast_ref::<StartIssue>().copied();
        let code = if err.is::<PortConflictError>() {
            "port_in_use"
        } else {
            stage.unwrap_or(StartIssue::Engine).code()
        };
        self.startup.phase = if stage == Some(StartIssue::Recovery) {
            "recovery_blocked"
        } else {
            "failed"
        };
        self.startup.delay = 0;
        self.last_error = Some(err.to_string());
        self.last_error_code = Some(code.into());
    }
}

fn backoff(attempt: u32, elapsed: Duration) -> Option<Duration> {
    let delay = Duration::from_secs(match attempt {
        0 => 2,
        1 => 5,
        _ => 10,
    });
    (elapsed + delay < WINDOW).then_some(delay)
}

/// Automatic route reattachment may reuse the installed document, but it
/// must never write a new selection or resurrect an edited/deleted profile.
enum Attempt {
    Boot,
    Requested(Option<i64>),
    Reattach(Box<KsuProfileDto>),
}

impl Attempt {
    async fn run_locked(&self, mgr: &Arc<EngineManager>) -> Result<KsuStatusResponse> {
        match self {
            Self::Boot => {
                mgr.ready_for_boot()?;
                mgr.start_locked(None).await
            }
            Self::Requested(id) => mgr.start_locked(*id).await,
            Self::Reattach(previous) => {
                let selected = mgr.resolve_profile(None).map_err(|_| StartIssue::Profile)?;
                // A rename or a metadata-only refresh must not prevent a
                // previously running tunnel from following the new routes.
                if selected.id != previous.id || selected.yaml_content != previous.yaml_content {
                    return Err(StartIssue::Profile.into());
                }
                mgr.start_candidate_locked(selected, None).await?;
                Ok(mgr.status())
            }
        }
    }
}

impl EngineManager {
    fn ready_for_boot(&self) -> Result<()> {
        #[cfg(target_os = "android")]
        {
            // Read only PackageManager's current table and the kernel route
            // lookup. No DNS query, remote ping or dependence on Wi-Fi alone.
            if !self.packages.ready_for_boot() {
                return Err(StartIssue::PackagesUnavailable.into());
            }
            if crate::android_net::detect_default_uplink_iface(self.daemon_cfg.bypass_mark)
                .is_none()
            {
                return Err(StartIssue::NetworkUnavailable.into());
            }
        }
        Ok(())
    }

    pub(super) fn cancel_resume(&self) {
        if let Some(token) = self.resume.lock().take() {
            token.cancel();
        }
    }

    /// Called once after binding the control socket and before serving requests.
    /// An ambiguous receipt disables the engine, never ping/status/stop.
    pub fn initialize(self: &Arc<Self>) {
        if let Err(err) =
            crate::android_net::cleanup_owned_network_state(self.store.data_dir(), &self.daemon_cfg)
        {
            warn!(stage = "recovery_blocked", kind = ?err.kind(), "Network recovery deferred");
            self.runtime_state
                .write()
                .failure(&StartIssue::Recovery.into());
            return;
        }
        match self.store.load_settings() {
            Ok(s) if s.settings.start_on_boot => {
                let token = CancellationToken::new();
                *self.resume.lock() = Some(token.clone());
                self.wait_for_start(Attempt::Boot, Instant::now(), 0, Duration::ZERO, token);
            }
            Ok(_) => {}
            Err(_) => self
                .runtime_state
                .write()
                .failure(&StartIssue::Profile.into()),
        }
    }

    pub(super) async fn start_requested(
        self: &Arc<Self>,
        profile_id: Option<i64>,
    ) -> Result<KsuStatusResponse> {
        let _guard = self.lifecycle_lock.lock().await;
        if self.running_profile_id().await.is_some() {
            // A live replacement owns its own restore/rollback result.
            // Don't overwrite it with a cold-start failure or a new attempt.
            return self.start_locked(profile_id).await;
        }
        self.start_or_retry_locked(profile_id).await
    }

    pub(super) async fn start_or_retry_locked(
        self: &Arc<Self>,
        profile_id: Option<i64>,
    ) -> Result<KsuStatusResponse> {
        self.attempt_locked(Attempt::Requested(profile_id)).await
    }

    pub(super) async fn reattach_locked(
        self: &Arc<Self>,
        profile: KsuProfileDto,
    ) -> Result<KsuStatusResponse> {
        self.attempt_locked(Attempt::Reattach(Box::new(profile)))
            .await
    }

    async fn attempt_locked(self: &Arc<Self>, plan: Attempt) -> Result<KsuStatusResponse> {
        self.cancel_resume();
        let start = Instant::now();
        match plan.run_locked(self).await {
            Ok(status) => Ok(status),
            Err(err) => {
                let token = CancellationToken::new();
                let err = public_start_error(err, false);
                if let Some(delay) = self.retry_delay(&err, start, 0) {
                    *self.resume.lock() = Some(token.clone());
                    self.wait_for_start(plan, start, 1, delay, token);
                    Ok(self.status())
                } else {
                    Err(err)
                }
            }
        }
    }

    fn retry_delay(&self, err: &anyhow::Error, start: Instant, attempt: u32) -> Option<Duration> {
        let stage = err.downcast_ref::<StartIssue>().copied();
        let mut snap = self.runtime_state.write();
        snap.failure(err);
        if !stage.is_some_and(StartIssue::transient) {
            warn!(stage = ?snap.last_error_code, attempt, "Startup stopped");
            return None;
        }
        // setup_res already retired all workers and guards. Never install a
        // second generation while the first still owns kernel resources.
        if self.tproxy_lease.pending()
            || !crate::android_net::pending_cleanup(self.store.data_dir()).is_empty()
        {
            snap.failure(&StartIssue::Recovery.into());
            return None;
        }
        let Some(delay) = backoff(attempt, start.elapsed()) else {
            warn!(stage = ?snap.last_error_code, attempt, "Startup retry window exhausted");
            return None;
        };
        snap.state = KsuServiceState::Connecting;
        snap.startup = Progress {
            phase: if stage == Some(StartIssue::NetworkUnavailable) {
                "waiting_network"
            } else {
                "retrying"
            },
            attempt: attempt + 1,
            delay: delay.as_secs() as u32,
        };
        warn!(stage = ?snap.last_error_code, attempt, retry_seconds = delay.as_secs(), "Startup deferred");
        Some(delay)
    }

    fn wait_for_start(
        self: &Arc<Self>,
        plan: Attempt,
        start: Instant,
        mut attempt: u32,
        mut delay: Duration,
        token: CancellationToken,
    ) {
        let mgr = self.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    biased;
                    () = token.cancelled() => return,
                    () = tokio::time::sleep(delay) => {}
                }
                let _guard = mgr.lifecycle_lock.lock().await;
                if token.is_cancelled() || mgr.running_profile_id().await.is_some() {
                    return;
                }
                if start.elapsed() >= WINDOW {
                    mgr.runtime_state
                        .write()
                        .failure(&StartIssue::Timeout.into());
                    break;
                }
                if matches!(plan, Attempt::Boot) {
                    match mgr.store.load_settings() {
                        Ok(state) if state.settings.start_on_boot => {}
                        Ok(_) => {
                            mgr.clear_wait();
                            break;
                        }
                        Err(_) => {
                            mgr.runtime_state
                                .write()
                                .failure(&StartIssue::Profile.into());
                            break;
                        }
                    }
                }
                let result = plan.run_locked(&mgr).await;
                let Err(err) = result else { break };
                let err = public_start_error(err, false);
                let Some(next) = mgr.retry_delay(&err, start, attempt) else {
                    break;
                };
                delay = next;
                attempt += 1;
            }
            // A replacement start might already have installed its own token.
            let mut active = mgr.resume.lock();
            if !token.is_cancelled() {
                active.take();
            }
        });
    }

    pub(super) fn clear_wait(&self) {
        let mut snap = self.runtime_state.write();
        if snap.state == KsuServiceState::Connecting || snap.startup.phase == "recovery_blocked" {
            snap.state = KsuServiceState::Stopped;
            snap.startup = Progress::default();
            snap.last_error = None;
            snap.last_error_code = None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn route_reattachment_retries_transient_failures_but_not_an_outdated_selection() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path()).unwrap());
        store
            .patch_settings(KsuSettingsPatch {
                mode: Some("system_proxy".into()),
                per_app: Some(KsuPerAppDto {
                    mode: "proxy".into(),
                    packages: vec!["test.package".into()],
                }),
                ..Default::default()
            })
            .unwrap();
        let add = |name: &str| {
            store
                .add_profile(
                    name.into(),
                    String::new(),
                    "rules: [\"MATCH,DIRECT\"]\n".into(),
                    Default::default(),
                    false,
                    24,
                )
                .unwrap()
        };
        let previous = add("Original");
        let other = add("Other");
        let mgr = EngineManager::new(
            store.clone(),
            Arc::new(DaemonConfig::default()),
            Arc::new(PackageUidCache::new(dir.path().join("packages.list"))),
        );
        let guard = mgr.lifecycle_lock.lock().await;
        let delay = mgr.retry_delay(&StartIssue::NetworkChanged.into(), Instant::now(), 0);
        assert_eq!(delay, Some(Duration::from_secs(2)));
        assert_eq!(
            mgr.status().runtime.last_error_code.as_deref(),
            Some("network_changed")
        );

        store
            .update_profile_meta(previous.id, "Renamed".into(), String::new())
            .unwrap();
        let waiting = mgr.reattach_locked(previous.clone()).await.unwrap().runtime;
        assert_eq!(waiting.startup_phase, "retrying");
        assert_eq!(
            waiting.last_error_code.as_deref(),
            Some("packages_unavailable")
        );
        store.select_profile(other.id).unwrap();
        let stale = Attempt::Reattach(Box::new(previous))
            .run_locked(&mgr)
            .await
            .unwrap_err();
        assert_eq!(
            stale.downcast_ref::<StartIssue>(),
            Some(&StartIssue::Profile)
        );
        drop(guard);
        let retired = mgr.stop().await;
        assert_eq!(retired.selected_profile_id, Some(other.id));
        assert!(retired.runtime.startup_phase.is_empty());
        assert!(mgr.resume.lock().is_none());
    }

    #[test]
    fn retry_is_bounded_and_does_not_relabel_network_errors_as_subscriptions() {
        let mut elapsed = Duration::ZERO;
        for idx in 0..20 {
            let Some(next) = backoff(idx, elapsed) else {
                break;
            };
            assert_eq!(next.as_secs(), [2, 5, 10][idx.min(2) as usize]);
            elapsed += next;
        }
        assert_eq!(elapsed.as_secs(), 87);
        assert!(backoff(9, elapsed).is_none());
        for issue in [
            StartIssue::NetworkUnavailable,
            StartIssue::NetworkChanged,
            StartIssue::PackagesChanged,
            StartIssue::Firewall,
            StartIssue::Recovery,
            StartIssue::Profile,
        ] {
            let err = public_start_error(anyhow!("SECRET").context(issue), true);
            let public = *err.downcast_ref::<StartIssue>().unwrap();
            assert_eq!(
                public,
                if issue == StartIssue::Profile {
                    StartIssue::Subscription
                } else {
                    issue
                }
            );
            assert_eq!(
                public.transient(),
                matches!(
                    issue,
                    StartIssue::NetworkUnavailable
                        | StartIssue::NetworkChanged
                        | StartIssue::PackagesChanged
                )
            );
            assert!(!format!("{err:?}").contains("SECRET"));
        }
    }
}
