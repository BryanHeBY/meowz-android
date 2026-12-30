#!/bin/sh
# KernelSU Manager action: print daemon status and toggle engine start/stop.

MODDIR=${0%/*}
. "$MODDIR/common.sh"

if du_managed; then
    echo "MeowZ lifecycle is managed by DroidUnit. Use the DU manager to start/stop the service."
    exit 0
elif du_mode_declared; then
    echo "Invalid MeowZ duManaged marker; refusing lifecycle action" >&2
    exit 1
fi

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

# Only the status header and cleanup marker are control fields. A later
# last_error line may include arbitrary text from a failed configuration.
status_header=$(printf '%s\n' "$status_out" | sed -n '1p')
cleanup_marker=$(printf '%s\n' "$status_out" | sed -n '2p')
case "$cleanup_marker" in
    cleanup_pending=*)
        echo "Retrying pending MeowZ cleanup..."
        exec "$CLI_BIN" --socket "$SOCK_PATH" stop
        ;;
esac
case "$status_header" in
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
