#!/bin/sh
# KernelSU Manager action: print daemon status and toggle engine start/stop.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

if ! is_daemon_running; then
    echo "meowz-daemon is not running; launching supervisor..."
    sh "$MODDIR/service.sh" >/dev/null 2>&1 &
    sleep 2
fi

status_out=$("$CLI_BIN" --socket "$SOCK_PATH" status 2>&1 || true)
echo "$status_out"

case "$status_out" in
    *"state=Connected"*|*"state=connected"*)
        echo "Stopping MeowZ engine..."
        "$CLI_BIN" --socket "$SOCK_PATH" stop
        ;;
    *)
        echo "Starting MeowZ engine..."
        "$CLI_BIN" --socket "$SOCK_PATH" start
        ;;
esac
