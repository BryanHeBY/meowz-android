# MeowZ KSU and DroidUnit paired packaging

This is an optional second packaging path, not a change to standard KSU ZIP format or APK
signing. Normal KSU build uses packaging/android-kernelsu/build.sh unchanged.
Normal service/action/uninstall scripts retain their existing lifecycle unless
exact module.prop duManaged=1 opts into the new mode. An invalid marker refuses
lifecycle actions rather than falling back.

## Ownership and state

- Native module ID meowz-ksu remains an independent thin skip_mount KSU
  substrate with the same module versionCode, original APK bytes, installer
  wrapper and sepolicy.rule. No daemon binary is embedded in thin ZIP.
- Thin boot service never spawns MeowZ. It requires root-owned private state,
  config and log directories, boot complete, Enforcing, the established APK
  UID, TUN character device, readable route/firewall API, and a temporary
  disposable /dev label probe. It holds the original supervisor flock,
  rejects existing owner PIDs, and publishes the exact current-boot
  root-only DU readiness record only after checks. It does not mutate the
  native module directory or module.prop after publishing.
- DU package ID meowz-managed owns service meowz-daemon. It requires native
  meowz-ksu at the original versionCode and authenticated substrate readiness.
  The managed manifest requires 30 s graceful stop, mandatory graceful
  cleanup status, cold-boot autostart of the enabled control daemon, and a dedicated
  /data/local/meowz/du-ready.sock readiness endpoint. The existing business
  UDS remains /dev/meowz/meowz.sock. The existing persisted MeowZ startOnBoot setting independently decides whether
  proxy engine/network forwarding starts after the control daemon initializes.
  No setting is rewritten by the split. The wrapper uses a one-run owned group,
  the same supervisor lock (FD9 explicitly inherited by flock on Android mksh) and exact PID start-time identity, same app UID
  relabel/ping logic. It never respawns itself; DU restart policy owns retries.
- State remains /data/local/meowz (config, profiles, ledger, network ownership
  journals). The thin installer refuses a live owner and does not recursively
  chown existing state. Optional GeoX is seeded only if absent. Existing APK, subscription,
  proxy settings, UID, signer, UDS, routing priorities and data are not migrated
  or rewritten. Native CLI compatibility shim resolves the verified active DU
  executable via root-only ductl; it never guesses a revision or falls back
  to an old native daemon. Native action/uninstall cannot independently start
  or stop DU-owned services or purge state.
- MeowZ Rust serve already owns a data-dir lease, handles TERM, stops Engine,
  retries owned TPROXY/TUN/system proxy cleanup and removes only its captured
  socket. Wrapper waits for exact direct child exit, invokes the existing
  lease-guarded offline cleanup, and reports nonzero on failed cleanup or
  surviving control socket after graceful stop. This protects the recovery
  journal; no iptables/nft/global route flush or arbitrary process kill.
- DU UnixSocket readiness checks owned peer group, on the private dedicated endpoint. The daemon publishes it only after the
  wrapper verifies exact child PID, labels the business UDS for the current APK
  UID, confirms a business ping and rechecks that UID. Signal and endpoint
  are only enabled by the managed invocation; the native mode never publishes
  the readiness endpoint. This proves control-plane readiness, not actual APK
  access or proxy engine health. Native boot probes are
  prerequisite observations, not evidence that TUN/TPROXY can actually start.

Any native directory/module.prop change after attestation invalidates DU's
current-boot metadata proof. Stop the DU service before explicitly re-running
the substrate probe and republishing; no readiness claim if the old lifecycle
owner still holds the lock. If KSU removes/disables the module externally,
stop DU first. DU cannot serialize external KernelSU Manager operations.

## Build and operator signing

The managed manifest explicitly requires the curated Android runtime bootstrap
whitelist (DroidUnit host code >= 3); Android system-proxy settings uses the
system settings command. No arbitrary caller environment is inherited.

For a paired build from current source with an authorized APK signing configuration:

    OUT_DIR=/new/paired DU_KEY_ID=OPERATOR_DU_KEY_ID bash scripts/build-ksu-du-bundle.sh

This yields a native standalone ZIP and APK, plus the thin ZIP and unsigned
DU inputs from identical native daemon/APK bytes. Its native module versionCode
is derived from the APK versionCode; existing standalone callers keep the legacy
version-code policy. CI uses disposable QA signing keys only; those cannot
update the existing production APK or enroll production DU trust. No public
release workflow or production signing secret is changed.

Use a known existing native KSU bundle whose SHA-256 and APK/daemon provenance
you already verified; no build or signer key is read by the preparation script.

    python3 packaging/android-kernelsu/build-du-bundle.py prepare \
      --source-zip /path/to/approved-meowz-ksu-module.zip \
      --expected-sha256 SHA256 --key-id OPERATOR_DU_KEY_ID \
      --out /new/prepared/path

This creates a thin KSU ZIP, signed-payload staging data, exact manifest JSON,
domain-separated manifest.signing.bin and hash receipt. The original native ZIP
and stand-alone signed APK are unchanged. Operator signs manifest.signing.bin
with approved Ed25519 key to a raw 64-byte signature outside this repository;
build script accepts only the signature and PEM public key, not private key or
password, and verifies the signature plus payload hashes before writing a new
deterministic DU TAR.GZ. Internal CI also validates uncompressed TAR and Zstd
against the identical signed TAR bytes; only .du.tar.gz is a formal release
artifact.

    python3 packaging/android-kernelsu/build-du-bundle.py finalize \
      --prepared /new/prepared/path --signature /approved/manifest.sig \
      --public-key /approved/operator.pub.pem --out /new/meowz-managed.du.tar.gz

No trust enrollment or install is included. The separate KSU ZIP and DU TAR.GZ
must not simultaneously own the original daemon. Real migration should first
record/stop the native owner and verify its existing cleanup, back up state,
stage both packages, reboot only when required for KSU substrate change, prove
the current boot attestation, then verify the enabled DU daemon starts; request an explicit start only if
needed and the provider is proven ready. Existing startOnBoot remains the
independent engine activation policy. Rollback stops DU and
verifies cleanup before returning to original native ZIP, while preserving data.
Do not run this sequence on the current user's device without direction.

## Host evidence / limitations

Host script fixtures cover exact attestation fields/hash/mode, changed boot,
pending marker and symlink rejection, malformed duManaged refusal, duplicate
supervisor exclusion, owned one-run/TERM behavior, cleanup failure preserving
records and no self-restart, byte-preserved APK/daemon packaging, disposable
Ed25519 signature verification. They do not prove ColorOS SELinux domain,
privileged firewall operations, TPROXY/TUN actual ownership, app RPC,
on-device startup/recovery, KSU module hot installation or retained route
cleanup under real traffic. No actual device operation has been performed.
