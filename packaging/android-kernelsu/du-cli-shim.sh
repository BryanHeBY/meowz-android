#!/system/bin/sh
# Preserve the historical native CLI pathname, but never guess a revision
# directory or run a stale native binary when DroidUnit owns the service.
[ "$(id -u)" = 0 ] || exit 1
entry=$(/data/adb/modules/droidunit/bin/ductl package resolve-executable meowz-managed bin/meowz-cli) ||
    { echo "No verified active MeowZ DU executable" >&2; exit 1; }
case "$entry" in /data/local/droidunit/packages/meowz-managed/revisions/*/payload/bin/meowz-cli) ;; *) exit 1;; esac
[ -f "$entry" ] && [ ! -L "$entry" ] && [ -x "$entry" ] || exit 1
exec "$entry" "$@"
