#!/system/bin/sh
# Signed DU payload entrypoint. No runtime configuration or trusted path
# comes from the caller. Native KSU is only an independently attested base.
BIN_DIR=$(dirname "$0")
MODDIR=/data/adb/modules/meowz-ksu
DATA_DIR=/data/local/meowz
CONF_FILE=$DATA_DIR/config/daemon.toml
PACKAGES_LIST=/data/system/packages.list
SOCK_DIR=/dev/meowz
DAEMON_PID_FILE=$DATA_DIR/logs/daemon.pid
SUPERVISOR_PID_FILE=$DATA_DIR/logs/supervisor.pid
DAEMON_LOG=$DATA_DIR/logs/daemon.log
SELINUX_SOCK_CTX=u:object_r:meowz_sock_file:s0
DAEMON_BIN=$BIN_DIR/meowz-daemon
CLI_BIN=$BIN_DIR/meowz-cli
. "$BIN_DIR/common.sh"
. "$BIN_DIR/du-readiness.sh"
. "$BIN_DIR/du-runner.sh"
umask 077
[ "$(id -u)" = 0 ] && [ "$(getenforce)" = Enforcing ] || exit 1
du_verify_readiness "$MODDIR" /data/local/droidunit /proc/sys/kernel/random/boot_id 0 ||
    { echo "MeowZ native DU substrate not attested for this boot" >&2; exit 1; }
du_run_once 0 "$(dirname "$BIN_DIR")/geox"
