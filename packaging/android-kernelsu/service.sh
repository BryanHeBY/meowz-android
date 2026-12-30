#!/bin/sh
# Boot-time supervisor for the MeowZ Android Bionic KernelSU daemon.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

if du_managed; then
    exec /system/bin/sh "$MODDIR/du-substrate.sh"
elif du_mode_declared; then
    echo "Invalid MeowZ duManaged marker; refusing lifecycle action" >&2
    exit 1
fi

umask 077
mkdir -p "$DATA_DIR/logs" || exit 1
lock_supervisor || exit 1
write_pid_file "$$" "$SUPERVISOR_PID_FILE" || exit 1
trap 'stop_daemon || exit 1; rm -f "$SUPERVISOR_PID_FILE"; exit 0' INT TERM

while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2 9>&-
done

reported_stages=
while [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ]; do
    stage=data_chown
    if chown 0:0 "$DATA_DIR" "$DATA_DIR/logs" 2>/dev/null; then
        stage=data_chmod
        chmod 0700 "$DATA_DIR" "$DATA_DIR/logs" 2>/dev/null && break
    fi
    report_pending 2>>"$DAEMON_LOG"
    sleep 1 9>&-
done

backoff=5
while [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ]; do
    rotate_log
    SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts \
        "$DAEMON_BIN" serve \
        --data-dir "$DATA_DIR" \
        --socket "$SOCK_PATH" \
        9>&- >>"$DAEMON_LOG" 2>&1 &
    daemon_pid=$!
    if write_pid_file "$daemon_pid" "$DAEMON_PID_FILE"; then
        wait_and_label_socket "$daemon_pid" "$start" >>"$DAEMON_LOG" 2>&1
    else
        kill "$daemon_pid" 2>/dev/null || true
    fi
    started_at=$(date +%s)
    wait "$daemon_pid"
    status=$?
    rm -f "$DAEMON_PID_FILE"
    ended_at=$(date +%s)
    if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
        break
    fi
    if [ $((ended_at - started_at)) -ge 60 ]; then
        backoff=5
    fi
    printf '%s meowz-daemon exited (%s); restarting in %ss\n' \
        "$(date '+%Y-%m-%d %H:%M:%S')" "$status" "$backoff" >>"$DAEMON_LOG"
    sleep "$backoff" 9>&- &
    wait "$!"
    if [ "$backoff" -lt 60 ]; then
        backoff=$((backoff * 2))
        if [ "$backoff" -gt 60 ]; then
            backoff=60
        fi
    fi
done

rm -f "$SUPERVISOR_PID_FILE"
