pub mod android_net;
pub mod cli;
mod command;
pub mod config_patch;
pub mod http_api;
mod lan;
pub mod peer_auth;
pub mod protocol;
pub mod runtime;
pub mod storage;
mod tproxy_lease;

// fork copies the process descriptor table, even for close-on-exec files.
// A sibling test spawning a child can therefore keep a dropped flock alive
// until exec. Only exclude that tiny spawn window from tests that assert
// immediate lock reacquisition. The lease tests can still race each other,
// and competing daemon processes keep exercising the real nonblocking lock.
#[cfg(test)]
static TEST_FORK_GATE: tokio::sync::RwLock<()> = tokio::sync::RwLock::const_new(());
