//! Host-side TCP/UDP only for packets attributed to an explicit direct exit.
//! All connection creation still passes through the Android lockdown check.
mod exit;

use super::Replies;
use crate::{host::Host, owner};
use futures::{SinkExt, StreamExt};
use std::{
    net::{Ipv4Addr, SocketAddr},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
};
use tokio::{
    sync::{mpsc, watch, Semaphore},
    task::JoinSet,
};

pub(super) struct Packet {
    pub epoch: u64,
    pub barrier: u64,
    pub payload: Vec<u8>,
}

pub(super) struct UdpDatagram {
    pub payload: Vec<u8>,
    pub src: SocketAddr,
    pub dst: SocketAddr,
}

async fn lookup_packages(src: SocketAddr, dst: SocketAddr) -> Vec<String> {
    static LOOKUPS: Semaphore = Semaphore::const_new(64);
    let Ok(permit) = LOOKUPS.try_acquire() else {
        return Vec::new();
    };
    tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let mut packages = owner::overlay_packages_sync(owner::IPPROTO_UDP, src, dst);
        packages.sort_unstable();
        packages.dedup();
        packages
    })
    .await
    .unwrap_or_default()
}

pub(super) async fn run(
    host: Arc<Host>,
    mut ingress: mpsc::Receiver<Packet>,
    mut reset: watch::Receiver<u64>,
    generation: Arc<AtomicU64>,
    dns_stub: Ipv4Addr,
    output: Replies,
) {
    let mut pending = None;
    loop {
        let Some(first) = (match pending.take() {
            Some(next) => Some(next),
            None => ingress.recv().await,
        }) else {
            return;
        };
        let current = *reset.borrow_and_update();
        if first.barrier != current {
            continue;
        }
        let stack = lwip::NetStack::with_buffer_size(256, 64);
        let (frames, mut tcp, udp) = match stack {
            Ok(stack) => stack,
            Err(error) => {
                log::error!("Could not start direct packet stack: {error}");
                return;
            }
        };
        let (mut tx, mut rx) = frames.split();
        let (udp_tx, mut udp_rx) = udp.split();
        let (reply_tx, mut reply_rx) = mpsc::channel::<UdpDatagram>(32);
        let mut jobs = JoinSet::new();
        let udp_flows = exit::udp::Flows::default();
        let epoch = first.epoch;
        if tx.send(first.payload).await.is_err() {
            return;
        }
        loop {
            tokio::select! {
                biased;
                changed = reset.changed() => {
                    if changed.is_err() { return; }
                    break;
                }
                Some(_) = jobs.join_next(), if !jobs.is_empty() => (),
                packet = ingress.recv() => {
                    let Some(packet) = packet else { return; };
                    if packet.barrier != current { continue; }
                    if packet.epoch != epoch {
                        pending = Some(packet);
                        break;
                    }
                    if tx.send(packet.payload).await.is_err() { return; }
                }
                frame = rx.next() => {
                    let Some(Ok(frame)) = frame else { return; };
                    output.send(epoch, &frame);
                }
                flow = tcp.next() => {
                    let Some((stream, _source, target)) = flow else { return; };
                    if jobs.len() < 128 {
                        let host = host.clone();
                        jobs.spawn(async move { let _ = exit::tcp(stream, target, &host).await; });
                    }
                }
                packet = udp_rx.next() => {
                    let Some((packet, src, dst)) = packet else { return; };
                    if dst.ip() == dns_stub && dst.port() == 53 {
                        if !(12..=4096).contains(&packet.len()) || jobs.len() >= 128 { continue; }
                        let host = host.clone();
                        let reply = reply_tx.clone();
                        let generation = generation.clone();
                        let revision = generation.load(Ordering::Acquire);
                        jobs.spawn(async move {
                            let result = tokio::task::spawn_blocking(move || host.raw_dns(&packet, revision, true)).await;
                            if let Ok(Some(payload)) = result {
                                if generation.load(Ordering::Acquire) == revision {
                                    let _ = reply.try_send(UdpDatagram { payload, src: dst, dst: src });
                                }
                            }
                        });
                    } else {
                        let owners = lookup_packages(src, dst).await;
                        if !owners.is_empty() {
                            udp_flows.transmit((src, dst), owners, packet, reply_tx.clone(), host.clone());
                        }
                    }
                }
                reply = reply_rx.recv() => {
                    let Some(reply) = reply else { return; };
                    let _ = udp_tx.send_to(&reply.payload, &reply.src, &reply.dst);
                }
            }
        }
        jobs.shutdown().await;
    }
}
