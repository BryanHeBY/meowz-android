#!/usr/bin/env bash
# Unified single-snapshot builder for MeowZ KSU (APK + ARM64 daemon + zero-mount ZIP).
# Guarantees the standalone APK and ZIP-embedded apk/meowz-ksu.apk are byte-identical
# and signed with the exact same persistent keystore (never a throwaway key).
set -euo pipefail
export LC_ALL=C

REPO_ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
VERSION="${VERSION:-0.1.0}"
BUILD_TYPE="${BUILD_TYPE:-release}"
OUT_DIR="${OUT_DIR:-$REPO_ROOT/ksu-daemon/target/bundle}"
PROFILE="${PROFILE:-release}"

if [[ "$BUILD_TYPE" != "release" && "$BUILD_TYPE" != "debug" ]]; then
    echo "BUILD_TYPE must be 'release' or 'debug' (got '$BUILD_TYPE')" >&2
    exit 2
fi

# Cargo.toml resolves its Core path dependencies under the sibling checkout.
CORE_DIR=$(realpath -e "$REPO_ROOT/../MeowZ")
if [[ -n "${MEOWZ_DIR:-}" && "$(realpath -e "$MEOWZ_DIR")" != "$CORE_DIR" ]]; then
    echo "MEOWZ_DIR must resolve to Cargo's Core checkout at $CORE_DIR" >&2
    exit 1
fi
MEOWZ_PIN=$(sed -n 's/^meowzDev=//p' "$REPO_ROOT/gradle/android-upstreams.properties")

verify_core_checkout() {
    MEOWZ_SHA=$(git -C "$CORE_DIR" rev-parse HEAD)
    if [[ ! "$MEOWZ_PIN" =~ ^[0-9a-f]{40}$ || "$MEOWZ_SHA" != "$MEOWZ_PIN" ]]; then
        echo "Core checkout commit $MEOWZ_SHA does not match meowzDev=$MEOWZ_PIN" >&2
        exit 1
    fi
    if ! git -C "$CORE_DIR" diff --quiet HEAD --; then
        echo "Core checkout at $CORE_DIR has tracked changes" >&2
        exit 1
    fi
}
verify_core_checkout

if [[ -z "${ANDROID_HOME:-}" ]]; then
    if [[ -f "$REPO_ROOT/local.properties" ]]; then
        ANDROID_HOME=$(awk -F= '/^sdk\.dir=/{print $2; exit}' "$REPO_ROOT/local.properties" | tr -d '\r')
    fi
fi
if [[ -z "${ANDROID_HOME:-}" || ! -d "$ANDROID_HOME" ]]; then
    echo "ANDROID_HOME is not set and could not be discovered from local.properties" >&2
    exit 1
fi

BT_DIR=$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
if [[ -z "$BT_DIR" || ! -x "$BT_DIR/apksigner" || ! -x "$BT_DIR/zipalign" || ! -x "$BT_DIR/aapt" ]]; then
    echo "Android build-tools missing apksigner/zipalign/aapt under $ANDROID_HOME/build-tools" >&2
    exit 1
fi

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -d "$ANDROID_HOME/ndk/28.2.13676358" ]]; then
        ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
    else
        ANDROID_NDK_HOME=$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
    fi
fi
if [[ -z "$ANDROID_NDK_HOME" || ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "ANDROID_NDK_HOME not found under $ANDROID_HOME/ndk" >&2
    exit 1
fi

if [[ -n "${KEYSTORE_PATH:-}" ]]; then
    [[ -f "$KEYSTORE_PATH" ]] || { echo "KEYSTORE_PATH not found: $KEYSTORE_PATH" >&2; exit 1; }
    KS_PATH="$KEYSTORE_PATH"
    KS_PASS="${KEYSTORE_PASSWORD:?Set KEYSTORE_PASSWORD when KEYSTORE_PATH is set}"
    KS_ALIAS="${KEY_ALIAS:?Set KEY_ALIAS when KEYSTORE_PATH is set}"
    KS_KEY_PASS="${KEY_PASSWORD:-$KS_PASS}"
    SIGNING_SOURCE="explicit-keystore"
else
    KS_PATH="${HOME}/.android/debug.keystore"
    if [[ ! -f "$KS_PATH" ]]; then
        echo "No KEYSTORE_PATH set and persistent debug keystore not found at $KS_PATH" >&2
        echo "Provide KEYSTORE_PATH/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD or create $KS_PATH first." >&2
        exit 1
    fi
    KS_PASS="android"
    KS_ALIAS="androiddebugkey"
    KS_KEY_PASS="android"
    SIGNING_SOURCE="persistent-debug-keystore"
fi

GIT_SHA=$(git -C "$REPO_ROOT" rev-parse HEAD)
SHORT_SHA=${GIT_SHA:0:9}
mkdir -p "$OUT_DIR"

GRADLE_ARGS=()
[[ "${GRADLE_OFFLINE:-0}" != 1 ]] || GRADLE_ARGS+=(--offline)
echo "=== [1/4] Building :mobile KSU ($BUILD_TYPE) from commit $SHORT_SHA ==="
if [[ "$BUILD_TYPE" == "release" ]]; then
    (cd "$REPO_ROOT" && ANDROID_HOME="$ANDROID_HOME" ./gradlew "${GRADLE_ARGS[@]}" :mobile:assembleKsuRelease)
    APK_INPUT="$REPO_ROOT/mobile/build/outputs/apk/ksu/release/mobile-ksu-release-unsigned.apk"
    if [[ ! -f "$APK_INPUT" ]]; then
        APK_INPUT="$REPO_ROOT/mobile/build/outputs/apk/ksu/release/mobile-ksu-release.apk"
    fi
    VERIFY_ARGS=(--release)
else
    (cd "$REPO_ROOT" && ANDROID_HOME="$ANDROID_HOME" ./gradlew "${GRADLE_ARGS[@]}" :mobile:assembleKsuDebug)
    APK_INPUT="$REPO_ROOT/mobile/build/outputs/apk/ksu/debug/mobile-ksu-debug.apk"
    VERIFY_ARGS=()
fi
[[ -f "$APK_INPUT" ]] || { echo "Expected KSU APK not found: $APK_INPUT" >&2; exit 1; }

STANDALONE_APK="$OUT_DIR/meowz-ksu-${VERSION}-${SHORT_SHA}.apk"
ALIGNED_TMP=$(mktemp "$OUT_DIR/.aligned.XXXXXX.apk")
trap 'rm -f "$ALIGNED_TMP"' EXIT

"$BT_DIR/zipalign" -P 16 -f 4 "$APK_INPUT" "$ALIGNED_TMP"
KS_PASS="$KS_PASS" KS_KEY_PASS="$KS_KEY_PASS" "$BT_DIR/apksigner" sign \
    --ks "$KS_PATH" \
    --ks-pass env:KS_PASS \
    --ks-key-alias "$KS_ALIAS" \
    --key-pass env:KS_KEY_PASS \
    --v4-signing-enabled false \
    --out "$STANDALONE_APK" \
    "$ALIGNED_TMP"

CERT_OUTPUT=$("$BT_DIR/apksigner" verify --print-certs "$STANDALONE_APK")
CERT_SHA256=$(printf '%s\n' "$CERT_OUTPUT" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF; exit}')
if [[ -z "$CERT_SHA256" ]]; then
    echo "Failed to extract signer certificate SHA-256" >&2
    exit 1
fi
if [[ -n "${EXPECTED_CERT_SHA256:-}" ]]; then
    NORM_EXPECTED=$(printf '%s' "$EXPECTED_CERT_SHA256" | tr '[:upper:]' '[:lower:]' | tr -d ': ')
    NORM_ACTUAL=$(printf '%s' "$CERT_SHA256" | tr '[:upper:]' '[:lower:]' | tr -d ': ')
    if [[ "$NORM_EXPECTED" != "$NORM_ACTUAL" ]]; then
        echo "Certificate SHA-256 mismatch: expected $NORM_EXPECTED, got $NORM_ACTUAL" >&2
        exit 1
    fi
fi
python3 "$REPO_ROOT/tools/verify-android-edition.py" ksu "$STANDALONE_APK" --aapt "$BT_DIR/aapt" "${VERIFY_ARGS[@]}"

echo "=== [2/4] Cross-compiling meowz-daemon (aarch64-linux-android, $PROFILE) ==="
ANDROID_NDK_HOME="$ANDROID_NDK_HOME" PROFILE="$PROFILE" CARGO_LOCKED="${CARGO_LOCKED:-1}" bash "$REPO_ROOT/scripts/build-ksu-daemon.sh"
verify_core_checkout
DAEMON_BIN="${CARGO_TARGET_DIR:-$REPO_ROOT/ksu-daemon/target}/aarch64-linux-android/$PROFILE/meowz-daemon"
[[ -f "$DAEMON_BIN" ]] || { echo "Daemon binary missing: $DAEMON_BIN" >&2; exit 1; }

echo "=== [3/4] Packaging zero-mount KernelSU module ZIP ==="
MODULE_ZIP="$OUT_DIR/meowz-ksu-module-${VERSION}-${SHORT_SHA}.zip"
MODULE_CODE_ARGS=()
# Opt in only for a paired DU/substrate release. Standalone legacy callers
# retain the existing module version-code policy by default.
case "${MODULE_VERSION_CODE_FROM_APK:-0}" in
    0) ;;
    1)
        apk_version_code=$("$BT_DIR/aapt" dump badging "$STANDALONE_APK" |
            sed -n "s/^package: .*versionCode='\([0-9][0-9]*\)'.*/\1/p")
        [[ "$apk_version_code" =~ ^[1-9][0-9]{0,17}$ ]] || exit 1
        MODULE_CODE_ARGS=(--version-code "$apk_version_code")
        ;;
    *) echo "Invalid MODULE_VERSION_CODE_FROM_APK" >&2; exit 2 ;;
esac
bash "$REPO_ROOT/packaging/android-kernelsu/build.sh" \
    --binary "$DAEMON_BIN" \
    --apk "$STANDALONE_APK" \
    --version "$VERSION" \
    "${MODULE_CODE_ARGS[@]}" \
    --out "$MODULE_ZIP"
cp -f "$MODULE_ZIP" "$REPO_ROOT/ksu-daemon/target/meowz-ksu-module.zip"

echo "=== [4/4] Verifying ZIP integrity & byte-identical APK ==="
python3 "$REPO_ROOT/packaging/android-kernelsu/test_package.py" "$MODULE_ZIP" --expected-apk "$STANDALONE_APK"

BADGING=$("$BT_DIR/aapt" dump badging "$STANDALONE_APK")
RECEIPT_PATH="$OUT_DIR/BUILD_RECEIPT.json"
python3 - "$RECEIPT_PATH" "$GIT_SHA" "$MEOWZ_SHA" "$VERSION" "$BUILD_TYPE" "$SIGNING_SOURCE" "$CERT_SHA256" \
    "$STANDALONE_APK" "$DAEMON_BIN" "$MODULE_ZIP" "$BADGING" <<'PY'
import hashlib
import json
import re
import sys
from pathlib import Path
from zipfile import ZipFile

(
    receipt_path,
    git_sha,
    meowz_sha,
    version,
    build_type,
    signing_source,
    cert_sha256,
    apk_path,
    daemon_path,
    zip_path,
    badging,
) = sys.argv[1:]

def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

pkg_match = re.search(r"package:\s+name='([^']+)'\s+versionCode='([^']+)'\s+versionName='([^']+)'", badging)
package_id, version_code, version_name = pkg_match.groups() if pkg_match else ("unknown", "0", "unknown")

with ZipFile(zip_path, "r") as zf:
    embedded_sha = hashlib.sha256(zf.read("apk/meowz-ksu.apk")).hexdigest()

apk_sha = sha256_file(apk_path)
assert embedded_sha == apk_sha, "Embedded APK digest does not match standalone APK"

receipt = {
    "gitCommit": git_sha,
    "meowzKernelCommit": meowz_sha,
    "moduleVersion": version,
    "buildType": build_type,
    "packageId": package_id,
    "versionName": version_name,
    "versionCode": int(version_code),
    "signingSource": signing_source,
    "certSha256": cert_sha256,
    "standaloneApk": apk_path,
    "standaloneApkSha256": apk_sha,
    "zipEmbeddedApkSha256": embedded_sha,
    "apkBytesIdentical": True,
    "daemonBinary": daemon_path,
    "daemonSha256": sha256_file(daemon_path),
    "moduleZip": zip_path,
    "moduleZipSha256": sha256_file(zip_path),
}
Path(receipt_path).write_text(json.dumps(receipt, indent=2) + "\n")
print(json.dumps(receipt, indent=2))
PY
