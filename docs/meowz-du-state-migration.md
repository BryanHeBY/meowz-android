# MeowZ state migration to a pure DroidUnit v2 package

The existing KSU and V1 managed editions keep `/data/local/meowz`.
The future V2 package keeps the package ID `meowz-managed` and uses DU state
`/data/local/droidunit/state/meowz-managed`; its daemon already accepts
`serve --data-dir` and the CLI supports `MEOWZ_DATA_DIR`. The existing
`--du-managed` Android guard deliberately remains V1-only until the new
readiness and authorization contract is implemented. No V2 production
package is emitted yet.

## Offline preparation and rollback

1. Quiesce the legacy daemon and verify successful owned network cleanup
   with its existing offline cleanup command before creating a private snapshot.
   Do not discard any pending TPROXY, owned-network or LAN ingress ledger.
2. Preserve the original snapshot untouched. On a trusted host, use
   `python3 tools/prepare-meowz-du-state.py --offline-snapshot /path/to/snapshot --staging-output /path/to/new-stage`.
   The tool verifies and copies only config, profiles, home and state; it
   refuses network cleanup records, symlinks, hardlinks, foreign ownership
   and existing destinations. It does not copy daemon locks, PID files,
   socket nodes or logs. It returns a file hash inventory without file contents.
3. The staging output is not installed automatically. The migration operator
   must check config/profile absolute paths, the retained APK signer,
   and the DU policy/endpoint contracts before populating the new state.
   Preserve the current app endpoint `/dev/meowz/meowz.sock`. The V2 packet
   path and logs/readiness sockets belong in separate runtime locations.
4. Rollback stops and cleans up the new daemon before reactivating the
   original package. Restore the original snapshot only if necessary; never
   run both daemons or replay the other daemon's network ownership records.

## DU 0.2.0 integration blockers

At the reviewed DU source 1515ee8, `src/policy.rs` allow matrix cannot
represent essential narrow network operations from the existing
`packaging/android-kernelsu/sepolicy.rule`: capabilities, raw IP sockets,
TUN character device and socket, netfilter and TCP diagnostic netlink,
route netlink writes, netd/fwmarkd/dnsproxyd socket operations, and
trusted system executable access. Linux capabilities are not a substitute
for SELinux's permission checks. A signed policy must provide bounded,
business-domain network rules, not broad KSU/su allowances. The native
package currently has no embedded kernel module; separate KO packaging
is not modified by this migration.

DU `DevSocketProxy` authorizes application callers at ingress but forwards
a new connection rather than providing the original kernel identity.
`ksu-daemon/src/peer_auth.rs` uses SO_PEERCRED and SO_PEERSEC plus package
ownership to decide Root versus App roles; treating the proxy UID as root
would break that boundary (including `allow_app_manage=false`).
The supported DU contract needs an original-FD or authenticated,
role-preserving broker path with real client package/signature checking,
and negative tests for untrusted clients. Do not disable SELinux
enforcement, trust generic host UID, or reopen arbitrary privileged
socket access to compensate.

These limitations are pre-install gates. Host fixtures do not establish
Android KernelSU Enforcing readiness.
