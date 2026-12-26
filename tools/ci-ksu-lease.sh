#!/usr/bin/env bash
# Exercise the Android build of serve and offline cleanup on a disposable
# GitHub emulator. Use a fresh app-owned store, no profiles and no root.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted &&
   "$(adb get-serialno)" =~ ^emulator-[0-9]+$ && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 &&
   "$(adb shell id -u | tr -d '\r')" == 2000 ]] ||
    { echo 'Requires an unprivileged GitHub Actions emulator' >&2; exit 1; }

# On API 35 the shell can create files in /data/local/tmp but binding a
# filesystem socket there fails with EACCES. Give the unmodified executable
# its own test UID and private data directory, with no permission grants.
binary=ksu-daemon/target/x86_64-linux-android/debug/meowz-daemon
pkg=io.github.bryanheby.meowz.leasetest
bt="$ANDROID_HOME/build-tools/36.0.0"
tmp=$(mktemp -d)
installed=false
cleanup() {
    if "$installed"; then adb uninstall "$pkg"; fi
    rm -rf -- "$tmp"
}
trap cleanup EXIT
cat > "$tmp/AndroidManifest.xml" <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">
    <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="35"/>
    <application android:debuggable="true" android:testOnly="true"
        android:hasCode="false" android:allowBackup="false" android:extractNativeLibs="true"/>
</manifest>
XML
"$bt/aapt2" link -I "$ANDROID_HOME/platforms/android-36/android.jar" \
    --manifest "$tmp/AndroidManifest.xml" -o "$tmp/raw.apk"
python3 - "$tmp/raw.apk" "$binary" <<'PY'
import sys
from zipfile import ZIP_DEFLATED, ZipFile
with ZipFile(sys.argv[1], "a") as apk:
    apk.write(sys.argv[2], "lib/x86_64/libdaemon.so", ZIP_DEFLATED, compresslevel=1)
PY
"$bt/zipalign" 4 "$tmp/raw.apk" "$tmp/aligned.apk"
keytool -genkeypair -noprompt -keystore "$tmp/test.p12" -storepass android -keypass android \
    -alias lease -dname 'CN=Disposable lease test' -keyalg RSA -validity 1
"$bt/apksigner" sign --ks "$tmp/test.p12" --ks-pass pass:android \
    --out "$tmp/test.apk" "$tmp/aligned.apk"
"$bt/apksigner" verify "$tmp/test.apk"
digest=$(sha256sum "$binary" | cut -d ' ' -f1)
if adb shell pm path "$pkg" | grep -q '^package:'; then
    echo "Refusing to replace an existing lease test package" >&2
    exit 1
fi
adb install -t "$tmp/test.apk"
installed=true
base=$(adb shell pm path "$pkg" | tr -d '\r')
[[ $base =~ ^package:/data/app/[a-zA-Z0-9_.=/~-]+/base\.apk$ ]]
base=${base#package:}
receipt="$tmp/receipt"
adb shell -T run-as "$pkg" /system/bin/env "EXPECTED=$digest" \
    "DAEMON=${base%/base.apk}/lib/x86_64/libdaemon.so" /system/bin/sh -s <<'GUEST' | tee "$receipt"
set -eu
umask 077
[ "$(id -u)" -ge 10000 ]
[ -x "$DAEMON" ]
[ "$(sha256sum "$DAEMON" | cut -d ' ' -f1)" = "$EXPECTED" ]
echo "Android daemon $EXPECTED verified, uid=$(id -u)"
cd "$(pwd -P)"
mkdir store
export MEOWZ_DATA_DIR="$PWD/store" MEOWZ_SOCKET="$PWD/ctrl.sock"
lock=store/daemon.lock
echo preserved > "$lock"
identity=$(stat -c '%d:%i' "$lock")
pid=
finish() {
    if [ -n "$pid" ]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" || true
    fi
    cat serve.log || true
}
trap finish EXIT
# Wait only for the control socket. Never enable the proxy engine.
for n in 1 2; do
    "$DAEMON" serve </dev/null > serve.log 2>&1 &
    pid=$!
    attempts=0
    until [ -S "$MEOWZ_SOCKET" ] && grep -q 'meowz-daemon listening on' serve.log; do
        kill -0 "$pid"
        attempts=$((attempts + 1))
        [ "$attempts" -lt 150 ]
        sleep 0.1
    done
    if "$DAEMON" cli cleanup </dev/null > contender.log 2>&1; then
        echo 'cleanup acquired a live daemon lease' >&2
        exit 1
    fi
    cat contender.log
    grep -q 'already holds this data directory' contender.log
    kill -TERM "$pid"
    wait "$pid"
    pid=
    [ ! -e "$MEOWZ_SOCKET" ]
    "$DAEMON" cli cleanup </dev/null
    [ "$(stat -c '%d:%i' "$lock")" = "$identity" ]
    [ "$(cat "$lock")" = preserved ]
    echo "PASS Android daemon lease cycle $n (serve, conflict, stop, cleanup, same inode)"
done
GUEST
for n in 1 2; do
    grep -q "^PASS Android daemon lease cycle $n " "$receipt"
done
