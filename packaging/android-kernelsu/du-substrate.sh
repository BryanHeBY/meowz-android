#!/system/bin/sh
# Thin KSU boot substrate: verify prerequisites and publish current-boot
# readiness. It never creates a supervisor or daemon process.
set -eu
MODDIR=$(dirname "$0")
. "$MODDIR/common.sh"
. "$MODDIR/du-readiness.sh"
DU_ROOT=/data/local/droidunit
BOOT_ID=/proc/sys/kernel/random/boot_id
umask 077
[ "$(id -u)" = 0 ] && du_managed || exit 1
# The root host creates its own state root. Do not invent an alternative.
waits=0
until du_private_dir "$DU_ROOT" 0; do
    [ "$waits" -lt 120 ] || { echo "DroidUnit root unavailable" >&2; exit 1; }
    [ ! -L "$DU_ROOT" ] || exit 1
    waits=$((waits+1))
    sleep 1
done
du_private_dir "$DATA_DIR" 0 && du_private_dir "$DATA_DIR/logs" 0 || exit 1
# Existing standalone supervisor is mutually exclusive. No kill or cleanup
# is attempted here: migration requires the old lifecycle owner to stop.
for file in "$DATA_DIR/logs/supervisor.lock" "$SUPERVISOR_PID_FILE" "$DAEMON_PID_FILE"; do
    if [ -e "$file" ] || [ -L "$file" ]; then du_private_file "$file" 0 || exit 1; fi
done
lock_supervisor || { echo "MeowZ supervisor still owned" >&2; exit 1; }
if pid_file_alive "$SUPERVISOR_PID_FILE" || pid_file_alive "$DAEMON_PID_FILE"; then
    echo "Existing MeowZ owner found; stop it before migration" >&2
    exit 1
fi
du_invalidate_readiness "$DU_ROOT" 0 || exit 1
waits=0
until [ "$(getprop sys.boot_completed)" = 1 ]; do
    [ "$waits" -lt 120 ] || { echo "Android boot not completed" >&2; exit 1; }
    waits=$((waits+1))
    sleep 1
done
du_allowed_module_prop "$MODDIR" 0 >/dev/null || exit 1
for dir in "$DATA_DIR" "$DATA_DIR/config" "$DATA_DIR/state" "$DATA_DIR/profiles" "$DATA_DIR/home" "$DATA_DIR/logs"; do
    du_private_dir "$dir" 0 || { echo "MeowZ state prerequisites unavailable" >&2; exit 1; }
done
du_private_file "$CONF_FILE" 0 || exit 1
[ "$(getenforce)" = Enforcing ] || { echo "SELinux Enforcing required" >&2; exit 1; }
[ -c /dev/tun ] || [ -c /dev/net/tun ] || { echo "TUN device unavailable" >&2; exit 1; }
resolve_app_uid >/dev/null || { echo "MeowZ KSU APK UID unavailable" >&2; exit 1; }
timeout -s KILL 3 ip rule show >/dev/null 2>&1 ||
    { echo "Android route inspection unavailable" >&2; exit 1; }
if ! timeout -s KILL 3 nft list tables >/dev/null 2>&1 &&
    ! timeout -s KILL 3 iptables -t mangle -S >/dev/null 2>&1; then
    echo "No readable firewall backend" >&2
    exit 1
fi
# Probe the loaded label in a disposable root-only directory on the same
# /dev tmpfs. Never change the real business socket or another daemon.
probe=$(mktemp -d /dev/.meowz-du-probe.XXXXXX) || exit 1
trap 'rmdir "$probe" 2>/dev/null || true' EXIT
trap 'exit 1' INT TERM
chmod 0700 "$probe" && chcon "$SELINUX_SOCK_CTX" "$probe" ||
    { echo "MeowZ SELinux socket type unavailable" >&2; exit 1; }
rmdir "$probe" || exit 1
trap - EXIT INT TERM
du_publish_readiness "$MODDIR" "$DU_ROOT" "$BOOT_ID" 0 || exit 1
echo "MeowZ DU substrate ready (not a running daemon)"
