#!/bin/sh
# Boot-time supervisor for the MeowZ Android Bionic KernelSU daemon.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done

mkdir -p "$DATA_DIR/logs"
chown 0:0 "$DATA_DIR" "$DATA_DIR/logs"
chmod 0700 "$DATA_DIR" "$DATA_DIR/logs"

printf '%s\n' "$$" > "$SUPERVISOR_PID_FILE"
trap 'stop_daemon; rm -f "$SUPERVISOR_PID_FILE"; exit 0' INT TERM

backoff=5
while [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ]; do
    rotate_log
    app_uid=$(resolve_app_uid || true)
    ensure_socket_dir "$app_uid" || true
    SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts \
        "$DAEMON_BIN" serve \
        --data-dir "$DATA_DIR" \
        --socket "$SOCK_PATH" \
        >>"$DAEMON_LOG" 2>&1 &
    daemon_pid=$!
    printf '%s\n' "$daemon_pid" > "$DAEMON_PID_FILE"
    wait_and_label_socket "$daemon_pid" >>"$DAEMON_LOG" 2>&1 || true
    started_at=$(date +%s)
    wait "$daemon_pid"
    status=$?
    ended_at=$(date +%s)
    if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
        break
    fi
    if [ $((ended_at - started_at)) -ge 60 ]; then
        backoff=5
    fi
    printf '%s meowz-daemon exited (%s); restarting in %ss\n' \
        "$(date '+%Y-%m-%d %H:%M:%S')" "$status" "$backoff" >>"$DAEMON_LOG"
    sleep "$backoff"
    if [ "$backoff" -lt 60 ]; then
        backoff=$((backoff * 2))
        if [ "$backoff" -gt 60 ]; then
            backoff=60
        fi
    fi
done

rm -f "$SUPERVISOR_PID_FILE"
