# Android upstream sync through c104e0b1b

This merge integrates [meow-rs/meow-android](https://github.com/meow-rs/meow-android/compare/8ef6b0aaf...c104e0b1b) from the common base `8ef6b0aaf` into MeowZ Android starting at `c8d01e4d5`. The first-parent commits contain the ports and tests. The second parent records the reviewed upstream history.

| Upstream | Resolution in MeowZ |
| --- | --- |
| #169 · `0445ca265` | Keep the MeowZ Core bundle and KSU daemon pins. The meow-rs 0.31.1 dependency changes and YAML fixtures target the retired `meow-android-ffi` crate. Its lockfile has no relationship to `ksu-daemon/Cargo.lock`. |
| #172 · `c701f2b51` | Pin selected applications first after filtering, including during search. Preserve order within each section and keep saved missing applications removable. |
| #173 · `9f5fbc9cc` | Keep the existing IPv6 policy. Global and per-profile overrides can inherit, force IPv6 on or force it off. A new default-off switch would override inherited profile choices. DNS AAAA has its own setting. |
| #163 · `485bb6a20` | Finish reading and closing responses before resuming callers. Propagate reader failures and allow cancellation during the read. Keep the shared `Call.awaitBody` entry point used by both editions, exit IP lookup and release checks. |
| #162 · `415a1bc4a` | Already covered by `InstalledAppsRepository` and the picker. System apps with launchers are visible and search includes otherwise hidden system packages. |
| #164 · `9e0daf5a8` | Use the existing session-bound `ControllerAccess` snapshot. On refresh failure only advertise cached groups when rows are visible. A successful empty response clears rows. A new controller session drops old groups and expanded state even if a stop event was missed. |
| #165 · `c104e0b1b` | The old Android `tun2socks.rs` loop is absent. Standard uses MeowZ Core's embedded TUN with per-flow UDP queues. The explicit direct lane also serializes by flow. These implementations have their own limits. No change to the native libraries or queue budgets. |

## Checking the integration

* `PerAppUiStateTest` covers ordering, search, and removal of missing selections.
* `MeowzAndroidApiTest` covers cancellation after reading starts, a truncated body, and exceptions in the reader.
* `ProxyGroupsReadinessTest` covers stale data, empty success and same-profile reconnect. `AdaptiveProxyScreenTest` covers the message and retry button on a device.
* To exercise the gated local HTTPS cases, run each mobile variant separately, e.g. `python3 -B tools/with_bounded_https.py ./gradlew :mobile:testStandardDebugUnitTest --rerun`.

Use `git log --oneline HEAD..upstream/main` after fetching upstream to check the next delta. Keep `origin/dev` as the tracking branch. Review the current Core and RustTier SDK pins separately from Android upstream changes.

## Captive portal settings from b274bea5c

[Upstream #177](https://github.com/meow-rs/meow-android/commit/b274bea5c52dfa8201c232977fb4b5d2ff692fc8) adds a default-on captive portal policy. MeowZ Standard makes it opt-in. The switch and custom domains apply together on the next VPN connection. A missing preference or invalid switch value leaves both routing and DNS unchanged.

With the switch on, a Standard proxy-only VPN can leave verified system portal login apps outside the tunnel. An explicit app allowlist takes precedence. A shared overlay keeps its existing application capture. In Rule mode, built-in and custom domains get `DIRECT` rules ahead of broad matches, while explicitly authored domain rules keep their meaning. Compatible Fake-IP blacklists get the same domain exceptions. The filter is reapplied when rebuilding the active DNS settings.

MeowZ keeps its physical-network DNS callbacks and configured upstreams. The pinned Core's YAML `system` policy does not dispatch to those callbacks, so the upstream DHCP nameserver override requires a separate Core change. The old `tun2socks` Global-mode override has no equivalent in the pinned host API. The override, RustTier private flavor, and KSU integration are outside this port. The disabled path uses the existing JNI start descriptor.
