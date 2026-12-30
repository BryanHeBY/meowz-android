use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::Arc;

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};
use tokio_util::sync::CancellationToken;
use tracing::info;
use tracing_subscriber::EnvFilter;

use ksu_daemon::android_net::PackageUidCache;
use ksu_daemon::cli::{run_cli, CliArgs};
use ksu_daemon::http_api::build_router;
use ksu_daemon::peer_auth::{PeerAuthConfig, PeerAuthUnixListener, PeerIdentity};
use ksu_daemon::runtime::EngineManager;
use ksu_daemon::storage::{DaemonConfig, Store};

#[derive(Debug, Parser)]
#[command(
    name = "meowz-daemon",
    version,
    about = "MeowZ KernelSU root daemon and CLI"
)]
struct Args {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    Serve {
        #[arg(long, default_value = "/data/local/meowz", env = "MEOWZ_DATA_DIR")]
        data_dir: PathBuf,
        #[arg(long, env = "MEOWZ_SOCKET")]
        socket: Option<PathBuf>,
        #[arg(long)]
        config: Option<PathBuf>,
        #[arg(long)]
        no_selinux_check: bool,
        /// DroidUnit-managed lifecycle: expose a private readiness socket only
        /// after the wrapper has verified and labelled the business socket.
        #[arg(long)]
        du_managed: bool,
    },
    Cli(CliArgs),
}

#[tokio::main]
async fn main() -> Result<()> {
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    tracing_subscriber::fmt().with_env_filter(filter).init();

    let args = Args::parse();
    match args.command {
        Command::Cli(cli_args) => run_cli(cli_args).await,
        Command::Serve {
            data_dir,
            socket,
            config,
            no_selinux_check,
            du_managed,
        } => run_serve(data_dir, socket, config, no_selinux_check, du_managed).await,
    }
}

async fn run_serve(
    data_dir: PathBuf,
    socket_override: Option<PathBuf>,
    config_override: Option<PathBuf>,
    no_selinux_check: bool,
    du_managed: bool,
) -> Result<()> {
    // Register before binding the business listener. A wrapper readiness
    // signal must never take the default termination action on startup.
    let du_signal = if du_managed {
        anyhow::ensure!(!no_selinux_check, "DU managed mode requires SELinux checks");
        #[cfg(target_os = "android")]
        anyhow::ensure!(
            data_dir == std::path::Path::new("/data/local/meowz")
                && unsafe { libc::geteuid() } == 0,
            "DU managed mode requires the owned Android root state"
        );
        Some(tokio::signal::unix::signal(
            tokio::signal::unix::SignalKind::user_defined1(),
        )?)
    } else {
        None
    };
    // A failure before bind looks like a missing socket to the app. Keep the
    // startup stage and the original error chain in the supervisor log.
    let _lease = ksu_daemon::storage::lock_data_dir(&data_dir)
        .context("acquire daemon data directory lease")?;
    let store = Arc::new(Store::open(&data_dir).context("open daemon data store")?);
    let cfg_path = config_override.unwrap_or_else(|| store.config_path());
    let mut cfg = DaemonConfig::load(&cfg_path).context("load daemon configuration")?;
    if let Some(sock) = socket_override {
        cfg.socket_path = sock.to_string_lossy().into_owned();
    }
    if no_selinux_check {
        cfg.enforce_selinux = false;
    }
    cfg.validate().context("validate daemon overrides")?;
    anyhow::ensure!(
        !du_managed || cfg.enforce_selinux,
        "DU managed mode requires configured SELinux checks"
    );
    let cfg = Arc::new(cfg);

    let packages = Arc::new(PackageUidCache::android_default());
    let engine = EngineManager::new(Arc::clone(&store), Arc::clone(&cfg), Arc::clone(&packages));

    let allowed_uids: HashSet<u32> = cfg.allowed_app_uids.iter().copied().collect();
    let auth = PeerAuthConfig {
        allow_app_manage: cfg.allow_app_manage,
        enforce_selinux: cfg.enforce_selinux,
        allowed_packages: Arc::new(cfg.allowed_app_packages.clone()),
        allowed_uids: Arc::new(parking_lot::RwLock::new(allowed_uids)),
        extra_root_uids: Arc::new(HashSet::new()),
        package_cache: Arc::clone(&packages),
    };

    let socket_path = PathBuf::from(&cfg.socket_path);
    let (listener, socket_owner) =
        PeerAuthUnixListener::bind_with_owner(&socket_path, auth.clone())
            .context("bind daemon control socket")?;
    let router = build_router(Arc::clone(&engine), auth);

    let shutdown = CancellationToken::new();
    let du_ready = du_signal.map(|signal| {
        let shutdown = shutdown.clone();
        let ready_dir = data_dir.clone();
        tokio::spawn(async move {
            let result =
                ksu_daemon::du_readiness::serve_after_label(ready_dir, signal, shutdown.clone())
                    .await;
            if result.is_err() {
                shutdown.cancel();
            }
            result
        })
    });
    let updater = engine.spawn_auto_updater(shutdown.clone());

    engine.initialize();
    engine.watch_lan(shutdown.clone());

    info!("meowz-daemon listening on {}", socket_path.display());

    let shutdown_signal = {
        let shutdown = shutdown.clone();
        async move {
            tokio::select! {
                _ = wait_for_shutdown() => {},
                _ = shutdown.cancelled() => {},
            }
            shutdown.cancel();
        }
    };

    let serving = axum::serve(
        listener,
        router.into_make_service_with_connect_info::<PeerIdentity>(),
    )
    .with_graceful_shutdown(shutdown_signal)
    .await;

    shutdown.cancel();
    // Fence queued retries before waiting on any background maintenance.
    engine.cancel_startup();
    let updates = updater.await;
    let status = engine.stop().await;
    // Retry through EngineManager so a retained live guard gets the first
    // chance to finish instead of competing against its own journal lock.
    let cleanup = if status.runtime.pending_cleanup.is_empty() {
        Ok(())
    } else {
        let pending = engine.stop().await.runtime.pending_cleanup;
        if pending.is_empty() {
            Ok(())
        } else {
            Err(anyhow::anyhow!("network cleanup pending: {pending:?}"))
        }
    };
    let unlink = socket_owner.remove_if_current();
    // Close and unlink DU's private readiness endpoint even if engine
    // cleanup failed; the wrapper retains the failure and ownership journal.
    let du_unlink = match du_ready {
        Some(task) => task.await.context("join DU readiness task")?,
        None => Ok(()),
    };
    cleanup?;
    du_unlink?;
    updates?;
    serving?;
    unlink.context("release daemon control socket")?;
    Ok(())
}

async fn wait_for_shutdown() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut term = signal(SignalKind::terminate()).expect("install SIGTERM handler");
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = term.recv() => {}
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}
