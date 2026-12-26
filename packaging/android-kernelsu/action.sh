#!/bin/sh
# KernelSU Manager action: print daemon status and toggle engine start/stop.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

if ! pid_file_alive "$SUPERVISOR_PID_FILE" && ! pid_file_alive "$DAEMON_PID_FILE"; then
    echo "meowz-daemon is not running; launching supervisor..."
    sh "$MODDIR/service.sh" >/dev/null 2>&1 &
fi

tries=0
until status_out=$("$CLI_BIN" --socket "$SOCK_PATH" status 2>&1); do
    tries=$((tries + 1))
    if [ "$tries" -ge 25 ]; then
        echo "Daemon not ready, retry after supervisor restart" >&2
        exit 1
    fi
    sleep 0.2
done
echo "$status_out"

case "$status_out" in
    *"state=Connected"*|*"state=connected"*)
        echo "Stopping MeowZ engine..."
        "$CLI_BIN" --socket "$SOCK_PATH" stop
        ;;
    *"state=Stopped"*|*"state=stopped"*)
        echo "Starting MeowZ engine..."
        "$CLI_BIN" --socket "$SOCK_PATH" start
        ;;
    *) echo "Engine transition pending" >&2; exit 1 ;;
esac
