#!/bin/sh
# KernelSU zero-mount module installer for MeowZ daemon.

SKIPUNZIP=0
SKIPMOUNT=1

if [ "$ARCH" != "arm64" ]; then
    abort "! MeowZ KSU module requires arm64 (got ${ARCH:-unknown})"
fi

MODDIR="$MODPATH"
. "$MODPATH/common.sh"

[ -f "$MODPATH/skip_mount" ] || : > "$MODPATH/skip_mount"

ui_print "- Preparing $DATA_DIR state hierarchy"
if [ -L "$DATA_DIR" ]; then
    abort "! Refusing symlink data directory $DATA_DIR"
fi
if du_managed; then
    . "$MODPATH/du-readiness.sh"
    umask 077
    # Preserve the existing installation byte-for-byte and avoid recursive
    # chown while handing its lifecycle to another owner.
    if [ ! -e "$DATA_DIR" ]; then mkdir "$DATA_DIR" || abort "! MeowZ data directory unavailable"; fi
    du_private_dir "$DATA_DIR" 0 || abort "! Unsafe existing MeowZ state"
    for dir in "$DATA_DIR/config" "$DATA_DIR/state" "$DATA_DIR/profiles" "$DATA_DIR/home" "$DATA_DIR/logs"; do
        if [ ! -e "$dir" ] && [ ! -L "$dir" ]; then mkdir "$dir" || abort "! State directory unavailable"; fi
        du_private_dir "$dir" 0 || abort "! Unsafe existing state directory"
    done
    [ ! -L "$DATA_DIR/logs/supervisor.lock" ] || abort "! Unsafe supervisor lock"
    lock_supervisor || abort "! Stop the current MeowZ owner before installing the DU substrate"
    if pid_file_alive "$SUPERVISOR_PID_FILE" || pid_file_alive "$DAEMON_PID_FILE"; then
        abort "! Stop the current MeowZ process before installing the DU substrate"
    fi
    if [ -e "$CONF_FILE" ] || [ -L "$CONF_FILE" ]; then
        du_private_file "$CONF_FILE" 0 || abort "! Unsafe existing MeowZ configuration"
    fi
elif du_mode_declared; then
    abort "! Invalid MeowZ duManaged marker"
else
    mkdir -p "$DATA_DIR/config" "$DATA_DIR/state" "$DATA_DIR/profiles" "$DATA_DIR/home" "$DATA_DIR/logs"
    chown -R 0:0 "$DATA_DIR"
    chmod 0700 "$DATA_DIR" "$DATA_DIR/config" "$DATA_DIR/state" "$DATA_DIR/profiles" "$DATA_DIR/home" "$DATA_DIR/logs"
fi

if [ ! -f "$CONF_FILE" ]; then
    cat > "$CONF_FILE" <<EOF
allow_app_manage = true
allowed_app_packages = ["$APP_PKG"]
enforce_selinux = true
socket_path = "$SOCK_PATH"
firewall_backend = "auto"
bypass_ifaces = ["rt*", "zt*", "tun*", "wg*", "lxc*", "veth*", "br*", "docker*", "virbr*", "tailscale*", "rmnet_ims*"]
route_table = $ROUTE_TABLE
route_rule_priority = $ROUTE_PRIO
bypass_mark = 0x00100000
intercept_mark = 0x00200000
EOF
    chmod 0600 "$CONF_FILE"
fi

if [ -d "$MODPATH/geox" ]; then
    for f in "$MODPATH/geox"/*; do
        [ -f "$f" ] || continue
        base=$(basename "$f")
        if [ ! -f "$DATA_DIR/home/$base" ]; then
            cp "$f" "$DATA_DIR/home/$base"
            chmod 0600 "$DATA_DIR/home/$base"
            ui_print "- Installed GeoX database: $base"
        fi
    done
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/skip_mount" 0 0 0644
if du_managed; then
    set_perm "$MODPATH/du-substrate.sh" 0 0 0755
    set_perm "$MODPATH/du-readiness.sh" 0 0 0755
    set_perm "$MODPATH/bin/meowz-cli" 0 0 0755
else
    set_perm "$MODPATH/bin/meowz-daemon" 0 0 0755
    set_perm "$MODPATH/bin/meowz-cli" 0 0 0755
fi
set_perm "$MODPATH/common.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755

if [ -f "$MODPATH/apk/meowz-ksu.apk" ] && command -v pm >/dev/null 2>&1; then
    ui_print "- Installing bundled MeowZ KSU app"
    if (if du_managed; then exec 9>&-; fi
        pm install -r "$MODPATH/apk/meowz-ksu.apk") >/dev/null 2>&1; then
        ui_print "- MeowZ KSU app installed"
    else
        ui_print "! Auto-install failed; please install apk/meowz-ksu.apk manually"
    fi
fi

app_uid=$(resolve_app_uid || true)
if [ -n "$app_uid" ]; then
    ui_print "- Detected $APP_PKG UID: $app_uid"
else
    ui_print "- Install $APP_PKG, then restart daemon or run module action"
fi

if du_managed; then exec 9>&-; fi
