#!/system/bin/sh
# Shared attestation format. Caller supplies fixed production paths; host
# fixtures call these functions with private temporary paths. No JSON script
# content is evaluated or sourced.

du_private_dir() {
    [ -d "$1" ] && [ ! -L "$1" ] && [ "$(stat -c '%u:%a' "$1")" = "$2:700" ]
}

du_private_file() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -c '%u:%a:%h' "$1")" = "$2:600:1" ]
}

du_allowed_module_prop() {
    [ -d "$1" ] && [ ! -L "$1" ] && [ "$(stat -c '%u' "$1")" = "$2" ] || return 1
    [ -f "$1/module.prop" ] && [ ! -L "$1/module.prop" ] &&
        [ "$(stat -c '%u:%h' "$1/module.prop")" = "$2:1" ] || return 1
    case "$(stat -c '%a' "$1/module.prop")" in 400|600|644) ;; *) return 1;; esac
    case "$(stat -c '%a' "$1")" in 700|755) ;; *) return 1;; esac
    [ "$(stat -c '%s' "$1/module.prop")" -le 65536 ] || return 1
    [ ! -e "$1/disable" ] && [ ! -L "$1/disable" ] &&
        [ ! -e "$1/remove" ] && [ ! -L "$1/remove" ] &&
        [ ! -e "$1/update" ] && [ ! -L "$1/update" ] || return 1
    awk -F= '
        $1=="id" {i++; id=$2}
        $1=="duManaged" {m++; managed=$2}
        $1=="versionCode" {v++; code=$2}
        END {if (i==1 && id=="meowz-ksu" && m==1 && managed=="1" &&
                  v==1 && code ~ /^[1-9][0-9]*$/ && length(code)<=18) print code; else exit 1}
    ' "$1/module.prop"
}

du_attestation_json() {
    du_code=$(du_allowed_module_prop "$1" "$3") || return 1
    du_boot=$(cat "$2") || return 1
    printf '%s\n' "$du_boot" | grep -Eq '^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$' || return 1
    du_hash=$(sha256sum "$1/module.prop" | cut -d ' ' -f1) || return 1
    printf '%s\n' "$du_hash" | grep -Eq '^[a-f0-9]{64}$' || return 1
    printf '{"schema_version":1,"id":"meowz-ksu","version_code":%s,"module_prop_sha256":"%s","boot_id":"%s","daemon_owner":"droidunit","substrate_ready":true}\n' "$du_code" "$du_hash" "$du_boot"
}

du_invalidate_readiness() {
    du_private_dir "$1" "$2" || return 1
    du_dir="$1/ksu-readiness"
    if [ ! -e "$du_dir" ] && [ ! -L "$du_dir" ]; then return 0; fi
    du_private_dir "$du_dir" "$2" || return 1
    du_record="$du_dir/meowz-ksu.json"
    if [ ! -e "$du_record" ] && [ ! -L "$du_record" ]; then return 0; fi
    du_private_file "$du_record" "$2" || return 1
    rm -f "$du_record"
}

du_publish_readiness() {
    # $1 native module root, $2 DU state root, $3 boot-ID file, $4 expected UID
    du_private_dir "$2" "$4" || return 1
    du_dir="$2/ksu-readiness"
    if [ ! -e "$du_dir" ] && [ ! -L "$du_dir" ]; then
        (umask 077; mkdir "$du_dir") || return 1
    fi
    du_private_dir "$du_dir" "$4" || return 1
    du_invalidate_readiness "$2" "$4" || return 1
    du_expected=$(du_attestation_json "$1" "$3" "$4") || return 1
    du_tmp=$(mktemp "$du_dir/.meowz-ksu.XXXXXX") || return 1
    if ! (umask 077; printf '%s\n' "$du_expected" > "$du_tmp") ||
        ! du_private_file "$du_tmp" "$4" ||
        ! mv -f "$du_tmp" "$du_dir/meowz-ksu.json"; then
        rm -f "$du_tmp"
        return 1
    fi
}

du_verify_readiness() {
    du_private_dir "$2" "$4" && du_private_dir "$2/ksu-readiness" "$4" ||
        return 1
    du_record="$2/ksu-readiness/meowz-ksu.json"
    du_private_file "$du_record" "$4" && [ "$(stat -c '%s' "$du_record")" -le 4096 ] || return 1
    du_expected=$(du_attestation_json "$1" "$3" "$4") || return 1
    [ "$(cat "$du_record")" = "$du_expected" ]
}
