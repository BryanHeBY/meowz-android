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
SOCK_DIR=/dev/meowz
SOCK_PATH=/dev/meowz/meowz.sock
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

apply_selinux_label() {
    target=$1
    command -v chcon >/dev/null 2>&1 || return 0
    chcon "$SELINUX_SOCK_CTX" "$target" >/dev/null 2>&1 || true
}

ensure_socket_dir() {
    app_uid=$1
    if [ -L "$SOCK_DIR" ]; then
        printf 'meowz-ksu: refusing symlink socket directory %s\n' "$SOCK_DIR" >&2
        return 1
    fi
    mkdir -p "$SOCK_DIR"
    if [ -n "$app_uid" ]; then
        chown "0:$app_uid" "$SOCK_DIR"
        chmod 0750 "$SOCK_DIR"
    else
        chown 0:0 "$SOCK_DIR"
        chmod 0700 "$SOCK_DIR"
    fi
    apply_selinux_label "$SOCK_DIR"
}

wait_and_label_socket() {
    daemon_pid=$1
    tries=0
    while [ "$tries" -lt 50 ]; do
        kill -0 "$daemon_pid" >/dev/null 2>&1 || return 1
        if [ -S "$SOCK_PATH" ]; then
            app_uid=$(resolve_app_uid || true)
            if [ -n "$app_uid" ]; then
                chown "0:$app_uid" "$SOCK_PATH"
                chmod 0660 "$SOCK_PATH"
            else
                chown 0:0 "$SOCK_PATH"
                chmod 0600 "$SOCK_PATH"
            fi
            apply_selinux_label "$SOCK_PATH"
            return 0
        fi
        sleep 0.1 2>/dev/null || sleep 1
        tries=$((tries + 1))
    done
    return 0
}

is_daemon_running() {
    [ -r "$DAEMON_PID_FILE" ] || return 1
    pid=$(tr -d ' \t\r\n' < "$DAEMON_PID_FILE")
    case "$pid" in
        ''|*[!0-9]*) return 1 ;;
    esac
    kill -0 "$pid" >/dev/null 2>&1
}

stop_pid_file() {
    pidfile=$1
    [ -r "$pidfile" ] || return 0
    pid=$(tr -d ' \t\r\n' < "$pidfile")
    case "$pid" in
        ''|*[!0-9]*) return 0 ;;
    esac
    kill "$pid" >/dev/null 2>&1 || return 0
    tries=0
    while kill -0 "$pid" >/dev/null 2>&1 && [ "$tries" -lt 25 ]; do
        sleep 0.2
        tries=$((tries + 1))
    done
}

stop_daemon() {
    stop_pid_file "$DAEMON_PID_FILE"
    rm -f "$SOCK_PATH" "$DAEMON_PID_FILE"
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
