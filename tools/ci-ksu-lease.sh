#!/usr/bin/env bash
# Exercise the Android build of serve and offline cleanup on a disposable
# GitHub emulator. Use a fresh shell-owned store, no profiles and no root.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted &&
   "$(adb get-serialno)" =~ ^emulator-[0-9]+$ && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 &&
   "$(adb shell id -u | tr -d '\r')" == 2000 ]] ||
    { echo 'Requires an unprivileged GitHub Actions emulator' >&2; exit 1; }

binary=ksu-daemon/target/x86_64-linux-android/debug/meowz-daemon
guest=$(adb shell mktemp -d /data/local/tmp/mz-lease.XXXXXXXX | tr -d '\r')
[[ $guest =~ ^/data/local/tmp/mz-lease\.[a-zA-Z0-9]{8}$ ]]
receipt=$(mktemp)
trap 'adb shell rm -rf "$guest"; rm -f "$receipt"' EXIT
adb push "$binary" "$guest/daemon"
adb shell -T "cd $guest && sh -s" <<'GUEST' | tee "$receipt"
set -eu
umask 077
chmod 700 daemon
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
    cat serve.log
}
trap finish EXIT
# Wait only for the control socket. Never enable the proxy engine.
for n in 1 2; do
    ./daemon serve >> serve.log 2>&1 &
    pid=$!
    attempts=0
    until [ -S "$MEOWZ_SOCKET" ]; do
        kill -0 "$pid"
        attempts=$((attempts + 1))
        [ "$attempts" -lt 150 ]
        sleep 0.1
    done
    if ./daemon cli cleanup > contender.log 2>&1; then
        echo 'cleanup acquired a live daemon lease' >&2
        exit 1
    fi
    cat contender.log
    grep -q 'already holds this data directory' contender.log
    kill -TERM "$pid"
    wait "$pid"
    pid=
    [ ! -e "$MEOWZ_SOCKET" ]
    ./daemon cli cleanup
    [ "$(stat -c '%d:%i' "$lock")" = "$identity" ]
    [ "$(cat "$lock")" = preserved ]
    echo "PASS Android daemon lease cycle $n (serve, conflict, stop, cleanup, same inode)"
done
GUEST
for n in 1 2; do
    grep -q "^PASS Android daemon lease cycle $n " "$receipt"
done
