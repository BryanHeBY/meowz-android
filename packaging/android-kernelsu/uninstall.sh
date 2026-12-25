#!/bin/sh
# Stop the daemon and clean up all managed TPROXY/TUN/system-proxy rules.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

stop_pid_file "$SUPERVISOR_PID_FILE"
stop_daemon
if [ -x "$DAEMON_BIN" ]; then
    "$DAEMON_BIN" cli cleanup --data-dir "$DATA_DIR" >/dev/null 2>&1 || true
fi
rm -rf "$SOCK_DIR"
rm -f "$SUPERVISOR_PID_FILE"

if [ "${MEOWZ_PURGE_DATA:-0}" = "1" ] && [ ! -L "$DATA_DIR" ]; then
    rm -rf "$DATA_DIR"
fi
