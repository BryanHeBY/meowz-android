use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::Arc;

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

use ksu_daemon::android_net::{cleanup_owned_network_state, PackageUidCache};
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
        } => run_serve(data_dir, socket, config, no_selinux_check).await,
    }
}

async fn run_serve(
    data_dir: PathBuf,
    socket_override: Option<PathBuf>,
    config_override: Option<PathBuf>,
    no_selinux_check: bool,
) -> Result<()> {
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
    let cfg = Arc::new(cfg);

    // Recover only resources explicitly recorded as owned by a prior run.
    cleanup_owned_network_state(&data_dir, &cfg).context("recover owned network state")?;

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
    let updater = engine.spawn_auto_updater(shutdown.clone());

    let boot = if store
        .load_settings()
        .is_ok_and(|s| s.settings.start_on_boot)
    {
        let start_engine = Arc::clone(&engine);
        let stopping = shutdown.clone();
        Some(tokio::spawn(async move {
            if stopping.is_cancelled() {
                return;
            }
            if let Err(err) = start_engine.start(None).await {
                warn!("start-on-boot engine launch failed: {err:#}");
            }
        }))
    } else {
        None
    };

    info!("meowz-daemon listening on {}", socket_path.display());

    let shutdown_signal = {
        let shutdown = shutdown.clone();
        async move {
            wait_for_shutdown().await;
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
    // A task in the middle of applying a candidate must finish under the lease.
    let startup = if let Some(boot) = boot {
        boot.await
    } else {
        Ok(())
    };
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
    cleanup?;
    startup?;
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
