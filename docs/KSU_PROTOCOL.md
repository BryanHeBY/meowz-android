# MeowZ KernelSU Daemon Protocol (`v1`)

This document defines the HTTP/1.1 + WebSocket protocol spoken over the single
KernelSU daemon Unix domain socket (`/dev/meowz/meowz.sock`) between
`:ksu-client` (`io.github.bryanheby.meowz.ksu`) and the standalone root daemon
(`ksu-daemon`).

## Transport & Security

- **Socket path**: `/dev/meowz/meowz.sock` (configurable in KSU client settings).
- **Directory/socket ownership**: `/dev/meowz` `0750 root:<app_uid>`,
  `meowz.sock` `0660 root:<app_uid>`, SELinux label `meowz_sock_file`.
- **Protocol**: HTTP/1.1 (no HTTP/2 cleartext / ALPN probes) and WebSocket over
  the same Unix domain socket. Client connects with `Proxy.NO_PROXY` and fake
  authority `http://meowz.local/`.
- **Server-side peer authentication**:
  - `SO_PEERCRED`: allow UID `0` (`PeerRole::Root`) and the resolved
    `io.github.bryanheby.meowz.ksu` UID (`PeerRole::App`).
  - `SO_PEERSEC` exact boundary matching in enforcing production builds:
    `PeerRole::App` bound to `u:r:untrusted_app(_all|_digits)?`,
    `PeerRole::Root` bound to `u:r:(ksu|su|magisk)`.
  - Optional `allow_app_manage = true|false` in `/data/local/meowz/config/daemon.toml`:
    when `false`, non-read-only `/ksu/*` and mutating Clash routes reject
    `PeerRole::App` with HTTP `403` (`{"error":"manage_disabled","message":"..."}`).
- **Client-side peer verification**:
  - Immediately after `LocalSocket.connect(...)` and before sending any bytes,
    `:ksu-client` verifies `localSocket.peerCredentials.uid == 0`; any mismatch
    closes the socket and throws `KsuPeerAuthException`.

## Single Source of Truth (SSOT)

All durable business state lives exclusively under `/data/local/meowz/`
(`0700 root:root`, symlink-refusing, atomic temp → `fsync` → `rename` → dir
`fsync`). The KSU APK stores only UI preferences (`themeMode`, `showExitIp`) and
the `socketPath` locally.

- Mutations to settings carry `expectedRevision` for optimistic locking. A
  stale revision returns HTTP `409 Conflict` with error code
  `"revision_conflict"`. Read the latest snapshot with `GET /ksu/status`
  and retry once only if the field being edited has not changed.
- An absent ping protocol version denotes legacy v1. A client must report an
  unsupported explicit version instead of confirming a compatible connection.
- DNS apply requests can send `expectedRunId` (empty when stopped). The response
  can distinguish `applied`, `saved` and `rejected`. A saved preference alone
  does not confirm a change to a running instance.
- YAML save and revert include the editor's original `expectedYaml`,
  `expectedUrl` and `expectedLastUpdated` (milliseconds). A stale editor gets
  HTTP 409 and must retain its draft. Legacy clients may omit these fields.
- Refresh preserves the v1 `result` and adds `outcome` (`applied`, `saved` or
  `skipped`). An update alone does not imply a runtime restart.
- Runtime `pendingCleanup` lists resources awaiting release. A stopped process
  can still have pending cleanup.
- Every mutation returns the **actual** readback state applied by the daemon
  (no optimistic client-side faking).

## Startup and the data directory lock

Serve and offline cleanup take the same nonblocking exclusive lock on
`daemon.lock`. Android uses the Core `try_lock_exclusive` helper backed by
libc `flock`. The file stays in place on normal exit and after a crash.
Only contention means another process holds the lease. Never delete or
replace the file to recover.

A missing control socket alone cannot identify which step failed. Check
`logs/daemon.log` for the first error while acquiring the lease, opening
the store, loading configuration, recovering the network or binding the
control socket. The supervisor waits for a successful ping from the same
daemon PID and process start time even if recovery takes over five seconds.
It slows its retries while the same child remains alive.

The KSU CI emulator exercises two startup, contention and clean shutdown
cycles on an empty, unprivileged Android store. A disposable test-only APK
with no permissions supplies the app-private directory and original x86_64
executable. The guest checks the installed hash before running it as the
test UID. It never installs the module or starts a proxy. Host tests also
cover abrupt exit, stale sockets and locked or torn journals. Device-specific
KernelSU startup and SELinux authorization still require separate validation.

The control socket remains available when network recovery blocks an
engine start. Read `runtime.startupPhase`, `lastErrorCode`, `retryAttempt`
and `retryInSeconds`. The delay is the scheduled backoff, in seconds.
An empty phase means there is no outstanding startup diagnostic.

| Phase | Meaning |
| --- | --- |
| `waiting_network` | The system has no usable uplink or complete route snapshot yet |
| `retrying` | The path or PackageManager snapshot changed or is unavailable |
| `failed` | Non-recoverable startup error or retry budget exhausted |
| `recovery_blocked` | Previous ownership or cleanup cannot be confirmed |

A cold start waits for PackageManager and the Android routing lookup. A
temporary failure can retry after 2, 5 and then 10 seconds per attempt,
with no new attempt after 90 seconds. Stop and manual start invalidate a
pending retry. A replacement always re-reads the current selection and
policy and requires a successful rollback before installing again.
`subscription_invalid` indicates a rejected subscription profile. Network,
package, port and firewall errors retain their own code even for a subscription.

## Network ownership and upgrades

Stop the previous engine before upgrading and check that `pendingCleanup` is
empty. A legacy TPROXY record only identifies a PID and selectors. It cannot
prove that any individual resources were installed. Migration can archive the exact legacy record after a stable kernel
inspection proves that neither address family has matching state. The daemon
checks native nftables messages without depending on an external nft binary.
A matching rule or uncertain inspection keeps the record in place. Resolve
those cases with the previous owner. Never delete records to force startup.

- The daemon holds its data-directory lease across startup, recovery and stop.
  The core maintains `state/tproxy-<boot-id>.journal` under that directory.
  Keep it private and exclude it from backups. Never move, edit or unlink
  journals. A live lock, a different namespace, an incomplete record or a
  missing creation acknowledgement prevents speculative deletion. Repeated
  Stop retries the live guard. Offline cleanup uses the same core journal.
- `state/owned_network.json` continues to track Android system proxy values
  and per-family TUN receipts. The exclusive nonpersistent TUN fd owns the
  device and its routes. Only confirmed policy rules and tagged OUTPUT entries
  from the same boot and namespace may be removed. A changed or ambiguous
  owner leaves cleanup pending.
- The daemon preserves the low 20 netd mark bits. Routing table 250 and
  priorities 9498 through 9500 are reserved for RT. The default KSU table
  and priority are 251 and 9600.
- For TUN and TPROXY the daemon rechecks interface and prefix exemptions
  before publishing the running state and every two seconds while connected.
  A failed sample retains the last confirmed plan and records a fault. A
  confirmed change updates TPROXY in place or restarts the TUN with the
  active profile. A TUN restart can interrupt existing connections.
- A typed listener conflict returns HTTP 409 `port_in_use`, including a
  candidate rejected during profile replacement. Check the current status
  for `profile_restored` or `profile_restore_failed`. An already committed
  settings patch reports runtime application errors through `applyError`.

## Error Envelope

Non-2xx `/ksu/*` responses return JSON:

```json
{
  "error": "revision_conflict | manage_disabled | invalid_request | not_found | conflict | unavailable | internal",
  "message": "Human-readable description",
  "code": "optional_machine_code"
}
```

## Root-Mounted MeowZ Clash API

The daemon mounts `meowz_api::ApiServer::trusted_local_router()` at `/` whenever
the engine is running: `/proxies`, `/group/*/adaptive/*`, `/rules`,
`/providers/proxies`, `/providers/rules`, `/connections`, `/configs`,
`/cache/dns/*`, `/dns/*`, `/statistics`, `/logbook`, `/traffic` (WS/HTTP),
`/logs` (WS/HTTP), `/memory` (WS/HTTP), `/api/proxy-groups`,
`/api/unlock/check`, `/version`.

## `/ksu/*` Endpoints

### Health & Runtime Control

| Method | Path | Description |
|---|---|---|
| `GET` | `/ksu/ping` | Liveness & identity (`ok`, `pid`, `daemonVersion`, `engineVersion`, `protocolVersion`, `allowAppManage`) |
| `GET` | `/ksu/status` | Full desired + actual snapshot (`KsuStatusResponse`) |
| `POST` | `/ksu/runtime/start` | Start engine with optional `{"profileId": 123}` → `KsuStatusResponse` |
| `POST` | `/ksu/runtime/stop` | Stop engine and tear down TPROXY/TUN/system proxy → `KsuStatusResponse` |
| `POST` | `/ksu/runtime/restart` | Restart runtime cleanly → `KsuStatusResponse` |
| `POST` | `/ksu/runtime/reload` | Reload selected profile/overrides → `KsuStatusResponse` |
| `PATCH` | `/ksu/settings` | Optimistic-locked update (`expectedRevision`, `mode`, `systemProxyAutoSet`, `mixedPort`, `tproxyPort`, `explicitEnabled`, `lanInterfaces`, `forwardEnabled`, `forwardInterfaces`, `routeMode`, `perApp`, `tunAddressPlan`, `startOnBoot`) → `KsuStatusResponse` |

`KsuStatusResponse` schema:

```json
{
  "daemonVersion": "0.1.0",
  "engineVersion": "1.4.2",
  "pid": 12345,
  "allowAppManage": true,
  "revision": 7,
  "runtime": {
    "state": "idle | connecting | connected | stopping | stopped",
    "runId": "uuid-or-null",
    "profileId": 1,
    "profileName": "Default",
    "desiredMode": "tproxy | tun | system_proxy",
    "actualMode": "tproxy | tun | system_proxy | null",
    "actualFirewallV4": "iptables | nftables | null",
    "actualFirewallV6": "iptables | nftables | null",
    "actualPorts": { "mixedPort": 7890, "tproxyPort": 7893 },
    "systemProxyApplied": false,
    "tunAddresses": { "ipv4Cidr": "172.19.0.1/30", "ipv6Cidr": "fdfe:dcba:9876::1/126" },
    "lastError": null,
    "lastErrorCode": null
  },
  "capabilities": {
    "tproxyV4": true,
    "tproxyV6": true,
    "firewallV4Backend": "iptables",
    "firewallV6Backend": "iptables",
    "tunSupported": true,
    "diagnostics": []
  },
  "settings": {
    "mode": "tproxy",
    "systemProxyAutoSet": false,
    "mixedPort": 7890,
    "tproxyPort": 7893,
    "allowLan": false,
    "routeMode": "rule | global | direct | null",
    "perApp": { "mode": "proxy | bypass", "packages": [] },
    "tunAddressPlan": { "ipv4Subnet": "172.19.0.0/30", "ipv6Subnet": "fdfe:dcba:9876::/126" },
    "startOnBoot": false
  },
  "traffic": { "txRate": 0, "rxRate": 0, "txTotal": 0, "rxTotal": 0 },
  "sessionStats": {
    "startedAt": 1700000000000,
    "wifiEthernet": { "upload": 0, "download": 0 },
    "cellular": { "upload": 0, "download": 0 },
    "other": { "upload": 0, "download": 0 }
  }
}
```

### Profiles & Subscriptions

| Method | Path | Body / Query | Response |
|---|---|---|---|
| `GET` | `/ksu/profiles` | — | `{"profiles":[KsuProfileDto]}` |
| `GET` | `/ksu/profiles/{id}` | — | `KsuProfileDto` |
| `POST` | `/ksu/profiles/subscription` | `{"name","url","autoUpdate","updateIntervalHours"}` | `KsuProfileDto` |
| `POST` | `/ksu/profiles/local` | `{"name","yamlContent"}` | `KsuProfileDto` |
| `PUT` | `/ksu/profiles/{id}` | `{"name","url"}` | `KsuProfileDto` |
| `PATCH` | `/ksu/profiles/{id}/auto-update` | `{"enabled","intervalHours"}` | `KsuProfileDto` |
| `POST` | `/ksu/profiles/{id}/select` | — | `KsuStatusResponse` |
| `POST` | `/ksu/profiles/{id}/duplicate` | `{"name"}` | `KsuProfileDto` |
| `POST` | `/ksu/profiles/{id}/refresh` | `{"onlyIfUnedited":bool}` | `{"result":"Updated|Superseded|Removed|Local|Skipped","profile":KsuProfileDto?}` |
| `PUT` | `/ksu/profiles/{id}/yaml` | `{"yamlContent"}` | `KsuProfileDto` |
| `POST` | `/ksu/profiles/{id}/revert-yaml` | — | `KsuProfileDto` |
| `PUT` | `/ksu/profiles/{id}/selected-proxy` | `{"proxyName"}` | `{"ok":true}` |
| `DELETE` | `/ksu/profiles/{id}` | — | `{"ok":true}` |

### Config Validation, Overrides & DNS

| Method | Path | Body / Query | Response |
|---|---|---|---|
| `POST` | `/ksu/config/validate` | `{"yaml","dnsSettingsJson","dnsWireOverrideJson"}` | `{"error":string?}` |
| `POST` | `/ksu/config/validate-structure` | `{"yaml"}` | `{"error":string?}` |
| `POST` | `/ksu/config/preview-overrides` | `{"yaml"}` | `{"json":string?}` |
| `GET` | `/ksu/overrides/global` | — | `{"json":string}` |
| `PUT` | `/ksu/overrides/global/section` | `{"section","expectedJson","candidateJson"}` | `{"json":string}` |
| `GET` | `/ksu/overrides/profiles/{id}` | — | `{"json":string}` |
| `PUT` | `/ksu/overrides/profiles/{id}/section` | `{"section","expectedJson","candidateJson"}` | `{"json":string}` |
| `GET` | `/ksu/dns/settings` | — | `{"settingsJson":string,"invalid":bool}` |
| `POST` | `/ksu/dns/apply` | `{"settingsJson","selectedProfileId":long}` | `{"issue":string?}` |
| `GET` | `/ksu/dns/status` | — | `{"statusJson":string?}` |
| `GET` | `/ksu/geox/fallback-country` | — | `{"available":bool}` |
| `GET` | `/ksu/geox/lookup?ip=...` | `ip` query param | `{"country","asn","org"}` |

### Probes, History & Diagnostics

| Method | Path | Body / Query | Response |
|---|---|---|---|
| `POST` | `/ksu/probes` | `{"id":long,"proxy":string,"kind":string,"arg":string}` | Raw probe JSON object |
| `DELETE` | `/ksu/probes/{id}` | — | `{"ok":true}` |
| `GET` | `/ksu/logbook` | `before`, `since`, `limit`, `level`, `kind` | `LogbookPage` JSON |
| `GET` | `/ksu/traffic/ledger` | `from`, `to`, `by`, `host`, `app`, `policy`, `interface` | `TrafficReport` JSON |
| `DELETE` | `/ksu/traffic/ledger` | — | `{"ok":bool}` |
| `GET` | `/ksu/traffic/daily` | — | `{"today":{"tx":0,"rx":0},"thisMonth":{"tx":0,"rx":0}}` |
| `GET` | `/ksu/diagnostics` | — | `{"events":[{"time","process","kind","code","pid"}]}` |
| `DELETE` | `/ksu/diagnostics` | — | `{"ok":true}` |

## KSU scoped LAN inputs

Read `GET /ksu/status` first. Presence of `runtime.lanInterfaces` indicates
support, including an empty array. Each row reports name, index, kind,
addresses with prefix, actual listening IPs, forwarding, explicitError and
forwardError. A row with index 0 represents an absent selected device.
Keep the configured `settings.allowLan` switch separate from the list of
addresses where a listener succeeded. A legacy true with no selections
requires the user to pick devices. Existing local mixed proxy users retain
their loopback address. Neither exposure is enabled on a new install.

Each card writes a separate `PATCH /ksu/settings` with the latest revision.
Examples for two consecutive edits on a test bridge are shown below.

```json
{"expectedRevision":1,"explicitEnabled":true,"lanInterfaces":[{"name":"lxcbr0","sources":["10.10.4.0/24"]}]}
```

```json
{"expectedRevision":2,"forwardEnabled":true,"forwardInterfaces":[{"name":"lxcbr0","sources":[]}]}
```

Use `explicitEnabled` only on writes so a stale client talking to an older
daemon cannot inadvertently request its wildcard listener. The existing
`allowLan` value is read back. Empty sources select directly connected
prefixes on the chosen interface. Explicit CIDRs narrow sources or specify
routed clients. Interface identity follows the selected device name.
An interface name does not identify a particular Wi-Fi access point.
Choose trusted networks, limit sources and configure proxy authentication
before exposing a listener. Cellular interfaces cannot be selected.

* The explicit HTTP/CONNECT listener uses the configured mixed port on
  selected device addresses and enforces source, profile ACL and Core
  authentication checks. It has no external SOCKS UDP listener.
* Transparent forwarding requires TPROXY. It uses the active Core
  backend per family, a separate receipt and a selected-interface
  PREROUTING policy for TCP/UDP. Android local OUTPUT and per-app
  handling remain separate. Local destinations, protected networks,
  DHCP and DNS including the bridge's 53 to 1053 chain remain outside
  interception. Use the client's existing DNS and the packet's original
  destination. No second container name lookup or forced DNS rewrite
  is installed. IP rules remain usable without a domain observation.
* A missing interface retains the selection and retires its listener
  and diversion. A mode without TPROXY retains the saved selection but
  reports `unsupported_mode`. Inactive families report
  `unsupported_family`. Inspect both actual results and error fields.
  An unverified withdrawal remains visible in `pendingCleanup`.
