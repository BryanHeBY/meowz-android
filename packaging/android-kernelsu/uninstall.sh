#!/bin/sh
# Stop the daemon and clean up all managed TPROXY/TUN/system-proxy rules.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

if du_managed; then
    . "$MODDIR/du-readiness.sh"
    # Never stop a DU-owned service or purge shared state from KSU.
    du_invalidate_readiness /data/local/droidunit 0 || exit 1
    if pid_file_alive "$DAEMON_PID_FILE" || pid_file_alive "$SUPERVISOR_PID_FILE"; then
        echo "Stop MeowZ in DroidUnit before removing its native substrate." >&2
        exit 1
    fi
    exit 0
elif du_mode_declared; then
    echo "Invalid MeowZ duManaged marker; refusing lifecycle action" >&2
    exit 1
fi

[ -d "$DATA_DIR" ] || exit 0
[ ! -L "$DATA_DIR" ] || exit 1
stop_pid_file "$SUPERVISOR_PID_FILE" || exit 1
mkdir -p "$DATA_DIR/logs" || exit 1
lock_supervisor || exit 1
stop_daemon || exit 1
if [ ! -x "$DAEMON_BIN" ] || ! "$DAEMON_BIN" cli cleanup --data-dir "$DATA_DIR"; then
    echo "MeowZ cleanup incomplete, preserving recovery records" >&2
    exit 1
fi
# A custom socket directory may contain other entries. Never purge it.
rmdir "$SOCK_DIR" 2>/dev/null || true

if [ "${MEOWZ_PURGE_DATA:-0}" = "1" ] && [ "$DATA_DIR" = /data/local/meowz ]; then
    rm -rf "$DATA_DIR"
fi
