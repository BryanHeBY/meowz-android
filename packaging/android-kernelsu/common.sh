#!/bin/sh
# Shared POSIX helpers for the MeowZ KernelSU module.

MODDIR=${MODDIR:-/data/adb/modules/meowz-ksu}
DATA_DIR=${DATA_DIR:-/data/local/meowz}
CONF_FILE=${CONF_FILE:-$DATA_DIR/config/daemon.toml}
PACKAGES_LIST=${PACKAGES_LIST:-/data/system/packages.list}
DAEMON_BIN=${DAEMON_BIN:-$MODDIR/bin/meowz-daemon}
CLI_BIN=${CLI_BIN:-$MODDIR/bin/meowz-cli}
DAEMON_PID_FILE=${DAEMON_PID_FILE:-$DATA_DIR/logs/daemon.pid}
SUPERVISOR_PID_FILE=${SUPERVISOR_PID_FILE:-$DATA_DIR/logs/supervisor.pid}
DAEMON_LOG=${DAEMON_LOG:-$DATA_DIR/logs/daemon.log}

APP_PKG=io.github.bryanheby.meowz.ksu
SOCK_DIR=${SOCK_DIR:-/dev/meowz}
SOCK_PATH=$SOCK_DIR/meowz.sock
SELINUX_SOCK_CTX=${SELINUX_SOCK_CTX:-u:object_r:meowz_sock_file:s0}
ROUTE_TABLE=251
ROUTE_PRIO=9600

resolve_app_uid() {
    [ -r "$PACKAGES_LIST" ] || return 1
    uid=$(awk -v pkg="$APP_PKG" '$1 == pkg { print $2; exit }' "$PACKAGES_LIST")
    case "$uid" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if [ "$uid" -lt 10000 ]; then
        return 1
    fi
    printf '%s\n' "$uid"
}

# Report each stage at most once per startup. Do not log ping payloads,
# package contents or the unbounded stderr of commands that keep failing.
report_pending() {
    case " $reported_stages " in
        *" $stage "*) return ;;
    esac
    reported_stages="$reported_stages $stage"
    printf 'meowz-ksu: still waiting (stage=%s)\n' "$stage" >&2
}

same_daemon() {
    pid_file_alive "$DAEMON_PID_FILE" && [ "$pid" = "$1" ] && [ "$start" = "$2" ]
}

socket_identity() {
    [ -d "$SOCK_DIR" ] && [ ! -L "$SOCK_DIR" ] &&
        [ -S "$SOCK_PATH" ] && [ ! -L "$SOCK_PATH" ] &&
        stat -c '%d:%i' "$SOCK_DIR" "$SOCK_PATH"
}

check_socket_owner() {
    stage=socket_changed
    same_daemon "$1" "$2" && [ "$(socket_identity)" = "$3" ]
}

set_socket_access() {
    stage="$1_chown"
    chown "0:$4" "$2" || return 1
    stage="$1_chmod"
    chmod "$3" "$2" || return 1
    stage="$1_chcon"
    chcon "$SELINUX_SOCK_CTX" "$2"
}

try_label_socket() {
    stage=socket_pending
    identity=$(socket_identity) && [ -n "$identity" ] || return 1
    # Bound the probe even if the daemon is wedged. Do not pass the
    # supervisor's lock descriptor to the CLI or its timeout wrapper.
    stage=ping_command
    reply=$(timeout -s KILL 2 "$CLI_BIN" --socket "$SOCK_PATH" ping 9>&-) || return 1
    stage=ping_reply
    printf '%s\n' "$reply" | grep -Eq '"ok"[[:space:]]*:[[:space:]]*true[[:space:]]*[,}]' || return 1
    printf '%s\n' "$reply" | grep -Eq '"pid"[[:space:]]*:[[:space:]]*'"$1"'[[:space:]]*[,}]' || return 1

    # The socket must already exist for the ping. Never recreate a vanished
    # directory, or label a replacement using the previous child's reply.
    app_uid=$(resolve_app_uid || true)
    if [ -n "$app_uid" ]; then
        dir_mode=0750
        sock_mode=0660
    else
        dir_mode=0700
        sock_mode=0600
    fi
    check_socket_owner "$1" "$2" "$identity" || return 1
    set_socket_access directory "$SOCK_DIR" "$dir_mode" "${app_uid:-0}" || return 1
    check_socket_owner "$1" "$2" "$identity" || return 1
    set_socket_access socket "$SOCK_PATH" "$sock_mode" "${app_uid:-0}" || return 1
    check_socket_owner "$1" "$2" "$identity"
}

wait_and_label_socket() {
    reported_stages=
    tries=0
    while same_daemon "$1" "$2"; do
        try_label_socket "$1" "$2" 2>/dev/null && return 0
        # Recovery may delay socket creation beyond the initial five seconds.
        # Failed pings and permission operations retry slowly from the outset.
        if [ "$stage" = socket_pending ] && [ "$tries" -lt 50 ]; then
            sleep 0.1 9>&- 2>/dev/null || sleep 1 9>&-
            tries=$((tries + 1))
        else
            report_pending
            sleep 1 9>&-
        fi
    done
    return 1
}

# Hold fd 9 across child exits and backoff. Close it when starting children.
lock_supervisor() {
    exec 9>>"$DATA_DIR/logs/supervisor.lock" || return 1
    # Android mksh marks descriptors opened with exec as close-on-exec.
    # Explicit self-redirection keeps this exact open file description
    # available to flock; the parent shell retains the lock afterwards.
    flock -n 9 9>&9
}

process_start() {
    # /proc/<pid>/stat field 22 is stable across exec and changes on PID reuse.
    sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | awk '$1 != "Z" {print $20}'
}

write_pid_file() {
    # Keep the captured start time in $start for the readiness check.
    start=$(process_start "$1")
    [ -n "$start" ] || return 1
    printf '%s %s\n' "$1" "$start" > "$2.tmp" && mv -f "$2.tmp" "$2"
}

pid_file_alive() {
    [ -r "$1" ] || return 1
    read -r pid start < "$1" || return 1
    case "$pid" in ''|*[!0-9]*|0|1) return 1 ;; esac
    [ -n "$start" ] && [ "$(process_start "$pid")" = "$start" ]
}

stop_pid_file() {
    pidfile=$1
    [ -e "$pidfile" ] || return 0
    [ -r "$pidfile" ] || return 1
    if pid_file_alive "$pidfile"; then
        kill "$pid" >/dev/null 2>&1 || return 1
        tries=0
        while pid_file_alive "$pidfile"; do
            if [ "$tries" -ge 25 ]; then
                echo "MeowZ process $pid has not exited, cleanup pending" >&2
                return 1
            fi
            sleep 0.2
            tries=$((tries + 1))
        done
    elif [ -n "$pid" ] && [ -z "$start" ] && kill -0 "$pid" >/dev/null 2>&1; then
        # A legacy pid file cannot safely identify a still-running process.
        echo "Unverified MeowZ PID, cleanup pending" >&2
        return 1
    fi
    rm -f "$pidfile"
}

stop_daemon() {
    stop_pid_file "$DAEMON_PID_FILE"
}

rotate_log() {
    [ -f "$DAEMON_LOG" ] || return 0
    size=$(wc -c < "$DAEMON_LOG" 2>/dev/null || printf 0)
    case "$size" in
        ''|*[!0-9]*) return 0 ;;
    esac
    if [ "$size" -gt 2097152 ]; then
        mv -f "$DAEMON_LOG" "${DAEMON_LOG}.1" 2>/dev/null || true
    fi
}

# Exact opt-in. A malformed/missing thin marker never falls through to the
# standalone daemon supervisor (the standalone ZIP omits du-substrate.sh).
du_managed() {
    [ -f "$MODDIR/module.prop" ] && [ ! -L "$MODDIR/module.prop" ] &&
        awk -F= '
            {k=$1; gsub(/^[[:space:]]+|[[:space:]]+$/, "", k)}
            tolower(k)=="dumanaged" {n++; if ($0=="duManaged=1") valid++}
            END {exit !(n==1 && valid==1)}
        ' "$MODDIR/module.prop"
}

du_mode_declared() {
    [ -e "$MODDIR/du-substrate.sh" ] || [ -L "$MODDIR/du-substrate.sh" ] ||
        { [ -f "$MODDIR/module.prop" ] && [ ! -L "$MODDIR/module.prop" ] &&
          awk -F= '
            {k=$1; gsub(/^[[:space:]]+|[[:space:]]+$/, "", k)}
            tolower(k)=="dumanaged" {found=1}
            END {exit !found}
          ' "$MODDIR/module.prop"; }
}
