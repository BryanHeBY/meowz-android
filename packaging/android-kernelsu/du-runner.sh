#!/system/bin/sh
# One owned process group, no backoff/restart loop. DroidUnit is the sole
# supervisor in the managed variant. This library accepts current common.sh
# variables so host fixtures can exercise it without a mobile device.

# GeoX databases are optional signed resources. Never overwrite an existing
# database/profile or follow a symlink into another location.
du_seed_geox() {
    [ -n "$1" ] && [ -d "$1" ] || return 0
    [ ! -L "$1" ] && du_private_dir "$DATA_DIR/home" "$2" || return 1
    for du_source in "$1"/*; do
        [ -e "$du_source" ] || continue
        [ -f "$du_source" ] && [ ! -L "$du_source" ] || return 1
        du_base=$(basename "$du_source")
        case "$du_base" in ''|.*|*[!A-Za-z0-9._-]*) return 1;; esac
        du_dest="$DATA_DIR/home/$du_base"
        if [ -e "$du_dest" ] || [ -L "$du_dest" ]; then
            du_private_file "$du_dest" "$2" || return 1
            continue
        fi
        du_temp=$(mktemp "$DATA_DIR/home/.geox.XXXXXX") || return 1
        if ! cp "$du_source" "$du_temp" || ! chmod 0600 "$du_temp" ||
            ! du_private_file "$du_temp" "$2" || ! mv -n "$du_temp" "$du_dest"; then
            rm -f "$du_temp"
            return 1
        fi
        [ ! -e "$du_temp" ] || rm -f "$du_temp"
        du_private_file "$du_dest" "$2" || return 1
    done
}

du_run_once() {
    du_owner=$1
    du_private_dir "$DATA_DIR" "$du_owner" &&
        du_private_dir "$DATA_DIR/logs" "$du_owner" || return 1
    for du_file in "$DATA_DIR/logs/supervisor.lock" "$SUPERVISOR_PID_FILE" "$DAEMON_PID_FILE"; do
        if [ -e "$du_file" ] || [ -L "$du_file" ]; then
            du_private_file "$du_file" "$du_owner" || return 1
        fi
    done
    lock_supervisor || { echo "MeowZ already supervised" >&2; return 1; }
    if pid_file_alive "$SUPERVISOR_PID_FILE" || pid_file_alive "$DAEMON_PID_FILE"; then
        echo "Existing MeowZ process identity; refusing duplicate ownership" >&2
        return 1
    fi
    du_ready_socket="$DATA_DIR/du-ready.sock"
    if [ -L "$SOCK_PATH" ] || [ -L "$SOCK_DIR" ] || [ -L "$du_ready_socket" ]; then
        echo "Unsafe existing MeowZ control path" >&2
        return 1
    fi
    if [ -S "$SOCK_PATH" ] &&
        timeout -s KILL 2 "$CLI_BIN" --socket "$SOCK_PATH" ping >/dev/null 2>&1; then
        echo "Existing live MeowZ control socket" >&2
        return 1
    fi
    # The native Rust bind path independently refuses any live/foreign
    # socket and only removes an exact proven stale socket. No unlink here.
    du_seed_geox "$2" "$du_owner" || return 1
    write_pid_file "$$" "$SUPERVISOR_PID_FILE" || return 1
    du_pid=
    du_child_start=
    du_stopping=0
    du_ready=0
    du_signal() {
        du_stopping=1
        if [ -n "$du_pid" ] && [ -n "$du_child_start" ] &&
            [ "$(process_start "$du_pid")" = "$du_child_start" ]; then
            kill -TERM "$du_pid" 2>/dev/null || true
        fi
    }
    # DU signals the entire owned group. Do not send a second signal from
    # the trap (it can interrupt the daemon's own graceful handler). Internal
    # readiness failure still calls du_signal to stop its exact child.
    trap 'du_stopping=1' INT TERM
    # No native restart loop and no inherited supervisor lock for the child.
    if [ "$du_stopping" -eq 1 ]; then
        rm -f "$SUPERVISOR_PID_FILE"
        trap - INT TERM
        return 1
    fi
    SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts \
        "$DAEMON_BIN" serve --du-managed --data-dir "$DATA_DIR" --socket "$SOCK_PATH" 9>&- &
    du_pid=$!
    du_child_start=$(process_start "$du_pid")
    if [ -n "$du_child_start" ] && write_pid_file "$du_pid" "$DAEMON_PID_FILE"; then
        # Keep the proven identity separate from common.sh helper variables.
        [ "$du_stopping" -eq 0 ] || du_signal
        du_attempt=0
        reported_stages=
        while [ "$du_stopping" -eq 0 ] &&
            [ "$(process_start "$du_pid")" = "$du_child_start" ]; do
            du_app_uid=$(resolve_app_uid || true)
            if [ -n "$du_app_uid" ] &&
                try_label_socket "$du_pid" "$du_child_start" 2>/dev/null &&
                [ "$(resolve_app_uid || true)" = "$du_app_uid" ] &&
                [ "$du_stopping" -eq 0 ] &&
                same_daemon "$du_pid" "$du_child_start"; then
                # DU must not mark the raw business socket as Ready before
                # current-UID ping/label checks. The exact child opens a
                # separate root-only readiness endpoint after this signal.
                if ! kill -USR1 "$du_pid"; then
                    du_signal
                    break
                fi
                du_wait=0
                while [ "$du_stopping" -eq 0 ] &&
                    same_daemon "$du_pid" "$du_child_start"; do
                    if [ -S "$du_ready_socket" ] && [ ! -L "$du_ready_socket" ] &&
                        [ "$(stat -c '%u:%a' "$du_ready_socket")" = "$du_owner:600" ]; then
                        du_ready=1
                        break
                    fi
                    du_wait=$((du_wait+1))
                    if [ "$du_wait" -ge 20 ]; then
                        echo "MeowZ private readiness endpoint unavailable" >&2
                        du_signal
                        break
                    fi
                    sleep 1 9>&-
                done
                break
            fi
            report_pending
            du_attempt=$((du_attempt+1))
            if [ "$du_attempt" -ge 90 ]; then
                echo "MeowZ socket readiness failed" >&2
                du_signal
                break
            fi
            sleep 1 9>&-
        done
    else
        echo "MeowZ daemon PID identity unavailable" >&2
        du_signal
    fi

    # wait can return early after a caught signal. Never run offline cleanup
    # until the exact child is reaped/has exited, rather than trusting a
    # numerical PID or unlinking another process's socket.
    while :; do
        wait "$du_pid"
        du_exit=$?
        if [ -z "$du_child_start" ] ||
            [ "$(process_start "$du_pid")" != "$du_child_start" ]; then
            # A trapped signal may have interrupted wait just as the child
            # exited. Ask the shell for its exact recorded child status once
            # more; a signalled/unknown status is never called graceful.
            if [ "$du_stopping" -eq 1 ] && [ "$du_exit" -ge 128 ]; then
                wait "$du_pid"
                du_exit=$?
            fi
            break
        fi
    done
    trap - INT TERM
    rm -f "$DAEMON_PID_FILE" "$SUPERVISOR_PID_FILE"
    # The Rust daemon already attempts graceful cleanup. Its offline cleanup
    # acquires the same data-dir lease and only replays its owned records;
    # a failed attempt preserves those records for recovery, no broad flush.
    if ! "$DAEMON_BIN" cli cleanup --data-dir "$DATA_DIR" 9>&-; then
        echo "MeowZ owned network cleanup pending; recovery records preserved" >&2
        return 1
    fi
    if [ "$du_stopping" -eq 1 ] && [ "$du_ready" -eq 1 ] && [ "$du_exit" -eq 0 ]; then
        if [ -e "$SOCK_PATH" ] || [ -L "$SOCK_PATH" ] ||
            [ -e "$du_ready_socket" ] || [ -L "$du_ready_socket" ]; then
            echo "MeowZ control/readiness socket still present after stop; recovery required" >&2
            return 1
        fi
        return 0
    fi
    if [ "$du_exit" -ne 0 ]; then return "$du_exit"; fi
    # A service that unexpectedly exits cleanly is still a lifecycle failure.
    return 1
}
