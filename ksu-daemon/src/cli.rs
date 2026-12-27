//! `meowz-daemon cli` subcommands speaking HTTP/1.1 over the daemon Unix socket,
//! plus offline root `cleanup`.

use std::path::PathBuf;

use anyhow::{anyhow, Context, Result};
use clap::{Args, Subcommand};
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::{Method, Request};
use hyper_util::rt::TokioIo;
use serde_json::json;
use tokio::net::UnixStream;

use crate::android_net::cleanup_for_uninstall;
use crate::protocol::{KsuProbeRequest, KsuProxyMode, KsuSettingsPatch, KsuStatusResponse};
use crate::storage::{DaemonConfig, Store};

#[derive(Debug, Args)]
pub struct CliArgs {
    #[arg(long, default_value = "/dev/meowz/meowz.sock", env = "MEOWZ_SOCKET")]
    pub socket: PathBuf,

    #[command(subcommand)]
    pub command: CliCommand,
}

#[derive(Debug, Subcommand)]
pub enum CliCommand {
    Ping,
    Status {
        #[arg(long)]
        json: bool,
    },
    Start {
        #[arg(long)]
        profile_id: Option<i64>,
    },
    Stop,
    Restart,
    Reload,
    Mode {
        mode: String,
    },
    Profiles,
    Probe {
        kind: String,
        #[arg(long, default_value = "")]
        proxy: String,
        #[arg(long, default_value = "")]
        url: String,
    },
    Cleanup {
        #[arg(long, default_value = "/data/local/meowz", env = "MEOWZ_DATA_DIR")]
        data_dir: PathBuf,
    },
}

pub async fn run_cli(args: CliArgs) -> Result<()> {
    match args.command {
        CliCommand::Cleanup { data_dir } => {
            let cfg_path = data_dir.join("config/daemon.toml");
            let _lease = crate::storage::lock_data_dir(&data_dir)?;
            let cfg = DaemonConfig::load(&cfg_path)?;
            cleanup_for_uninstall(&data_dir, &cfg)?;
            println!("cleaned up managed TPROXY, TUN, and system proxy state");
            Ok(())
        }
        CliCommand::Ping => {
            let body = unix_request(&args.socket, Method::GET, "/ksu/ping", None).await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Status { json: as_json } => {
            let body = unix_request(&args.socket, Method::GET, "/ksu/status", None).await?;
            if as_json {
                println!("{body}");
            } else {
                let st: KsuStatusResponse = serde_json::from_str(&body)?;
                println!(
                    "daemon={} engine={} state={:?} desired={} actual={:?} fw4={:?} fw6={:?} mixed={} tproxy={} rev={}",
                    st.daemon_version,
                    st.engine_version,
                    st.runtime.state,
                    st.runtime.desired_mode.as_wire(),
                    st.runtime.actual_mode.map(KsuProxyMode::as_wire),
                    st.runtime.actual_firewall_v4,
                    st.runtime.actual_firewall_v6,
                    st.runtime.actual_ports.mixed_port,
                    st.runtime.actual_ports.tproxy_port,
                    st.revision,
                );
                if !st.runtime.pending_cleanup.is_empty() {
                    println!("cleanup_pending={:?}", st.runtime.pending_cleanup);
                }
                if let Some(err) = st.runtime.last_error {
                    println!("last_error={err}");
                }
            }
            Ok(())
        }
        CliCommand::Start { profile_id } => {
            let payload = serde_json::to_string(&json!({ "profileId": profile_id }))?;
            let body = unix_request(
                &args.socket,
                Method::POST,
                "/ksu/runtime/start",
                Some(payload),
            )
            .await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Stop => {
            let body = unix_request(&args.socket, Method::POST, "/ksu/runtime/stop", None).await?;
            println!("{body}");
            let status: KsuStatusResponse = serde_json::from_str(&body)?;
            if !status.runtime.pending_cleanup.is_empty() {
                return Err(anyhow!(
                    "Engine stopped, network cleanup pending: {:?}",
                    status.runtime.pending_cleanup
                ));
            }
            Ok(())
        }
        CliCommand::Restart => {
            let body =
                unix_request(&args.socket, Method::POST, "/ksu/runtime/restart", None).await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Reload => {
            let body =
                unix_request(&args.socket, Method::POST, "/ksu/runtime/reload", None).await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Mode { mode } => {
            let parsed = KsuProxyMode::parse_wire(&mode).ok_or_else(|| {
                anyhow!("unknown mode '{mode}' (expected tproxy, tun, or system_proxy)")
            })?;
            let status_raw = unix_request(&args.socket, Method::GET, "/ksu/status", None).await?;
            let status: KsuStatusResponse = serde_json::from_str(&status_raw)?;
            let patch = KsuSettingsPatch {
                expected_revision: Some(status.revision),
                mode: Some(parsed.as_wire().into()),
                ..Default::default()
            };
            let payload = serde_json::to_string(&patch)?;
            let body =
                unix_request(&args.socket, Method::PATCH, "/ksu/settings", Some(payload)).await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Profiles => {
            let body = unix_request(&args.socket, Method::GET, "/ksu/profiles", None).await?;
            println!("{body}");
            Ok(())
        }
        CliCommand::Probe { kind, proxy, url } => {
            let payload = serde_json::to_string(&KsuProbeRequest {
                id: 1,
                proxy,
                kind,
                arg: url,
            })?;
            let body =
                unix_request(&args.socket, Method::POST, "/ksu/probes", Some(payload)).await?;
            println!("{body}");
            Ok(())
        }
    }
}

pub async fn unix_request(
    socket_path: &std::path::Path,
    method: Method,
    path: &str,
    json_body: Option<String>,
) -> Result<String> {
    let stream = UnixStream::connect(socket_path)
        .await
        .with_context(|| format!("connect {}", socket_path.display()))?;
    let io = TokioIo::new(stream);
    let (mut sender, conn) = hyper::client::conn::http1::handshake(io).await?;
    tokio::spawn(async move {
        let _ = conn.await;
    });
    let payload = json_body.unwrap_or_default();
    let req = Request::builder()
        .method(method)
        .uri(path)
        .header(hyper::header::HOST, "meowz.local")
        .header(hyper::header::CONTENT_TYPE, "application/json")
        .body(Full::new(Bytes::from(payload)))?;
    let resp = sender.send_request(req).await?;
    let status = resp.status();
    let bytes = resp.into_body().collect().await?.to_bytes();
    let text = String::from_utf8_lossy(&bytes).into_owned();
    if !status.is_success() {
        anyhow::bail!("HTTP {status}: {text}");
    }
    Ok(text)
}

#[allow(dead_code)]
fn _store_ref(_: &Store) {}

#[cfg(test)]
mod cleanup_tests {
    use super::*;

    async fn cleanup(dir: &std::path::Path) -> Result<()> {
        run_cli(CliArgs {
            socket: dir.join("test.sock"),
            command: CliCommand::Cleanup {
                data_dir: dir.to_owned(),
            },
        })
        .await
    }

    #[tokio::test]
    async fn offline_cleanup_obeys_lease_and_never_assumes_missing_ownership() {
        let _lease_window = crate::TEST_FORK_GATE.read().await;
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        let lease = crate::storage::lock_data_dir(dir).unwrap();
        assert!(cleanup(dir).await.is_err());
        drop(lease);
        cleanup(dir).await.unwrap();
        let store = Store::open(dir).unwrap();
        let path = crate::android_net::owned_state_path(dir);
        std::fs::write(&path, "bad").unwrap();
        assert!(cleanup(dir).await.is_err());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "bad");
        std::fs::remove_file(&path).unwrap();
        std::fs::write(store.config_path(), "invalid").unwrap();
        assert!(cleanup(dir).await.is_err());
        std::fs::write(store.config_path(), "").unwrap();
        cleanup(dir).await.unwrap();
    }
}
