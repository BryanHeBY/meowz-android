#!/usr/bin/env bash
# Package an Android ARM64 Bionic meowz-daemon binary into a deterministic
# zero-mount KernelSU module ZIP (optionally bundling KSU APK and GeoX DBs).
set -euo pipefail
export LC_ALL=C

BINARY=""
APK=""
GEOX_DIR=""
VERSION="0.1.0"
VERSION_CODE=""
OUT=""

while (( $# > 0 )); do
    case "$1" in
        --binary) BINARY="$2"; shift 2 ;;
        --apk) APK="$2"; shift 2 ;;
        --geox-dir) GEOX_DIR="$2"; shift 2 ;;
        --version) VERSION="$2"; shift 2 ;;
        --version-code) VERSION_CODE="$2"; shift 2 ;;
        --out) OUT="$2"; shift 2 ;;
        *)
            echo "Unknown option: $1" >&2
            echo "Usage: $0 --binary PATH [--apk PATH] [--geox-dir PATH] [--version X.Y.Z] [--version-code N] --out PATH" >&2
            exit 2
            ;;
    esac
done

if [[ -z "$BINARY" || -z "$OUT" ]]; then
    echo "Usage: $0 --binary PATH [--apk PATH] [--geox-dir PATH] [--version X.Y.Z] [--version-code N] --out PATH" >&2
    exit 2
fi

[[ $VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Invalid version: $VERSION" >&2; exit 2; }
if [[ -z "$VERSION_CODE" ]]; then
    IFS=. read -r major minor patch <<< "$VERSION"
    VERSION_CODE=$(( major * 10000 + minor * 100 + patch ))
fi

binary_src=$(realpath "$BINARY")
[[ -f "$binary_src" ]] || { echo "Binary not found: $binary_src" >&2; exit 2; }

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
out_dir=$(dirname "$OUT")
mkdir -p "$out_dir"
out_zip=$(realpath -m "$OUT")

scratch=$(mktemp -d "$out_dir/.stage.XXXXXX")
trap 'rm -rf "$scratch"' EXIT

# Verify ELF is ARM64 and links only against Bionic/Android system libs.
python3 - "$binary_src" <<'PY'
import re
import shutil
import subprocess
import sys

binary = sys.argv[1]
readelf = shutil.which("readelf")
if not readelf:
    with open(binary, "rb") as f:
        header = f.read(20)
    assert header[:4] == b"\x7fELF", "not an ELF binary"
    assert header[4] == 2, "not ELF64"
    e_machine = int.from_bytes(header[18:20], "little")
    assert e_machine == 183, f"expected EM_AARCH64 (183), got {e_machine}"
    print("ELF header verified (AArch64; readelf not installed for DT_NEEDED check)")
    sys.exit(0)

hdr = subprocess.check_output([readelf, "-h", binary], text=True)
assert "ELF64" in hdr, "expected ELF64"
assert "AArch64" in hdr, "expected AArch64"

dyn = subprocess.check_output([readelf, "-d", binary], text=True)
needed = re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", dyn)
allowed = {"libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so", "libz.so"}
unexpected = [lib for lib in needed if lib not in allowed]
if unexpected:
    raise SystemExit(f"Unexpected DT_NEEDED libraries: {unexpected} (all: {needed})")
print(f"ELF verified: AArch64, DT_NEEDED={needed}")
PY

stage="$scratch/module"
mkdir -p "$stage/bin" "$stage/META-INF/com/google/android"

sed -e "s/@VERSION@/$VERSION/g" -e "s/@VERSION_CODE@/$VERSION_CODE/g" \
    "$source_dir/module.prop.in" > "$stage/module.prop"
: > "$stage/skip_mount"
chmod 0644 "$stage/skip_mount"
install -m 0755 "$binary_src" "$stage/bin/meowz-daemon"
install -m 0755 "$source_dir/meowz-cli" "$stage/bin/meowz-cli"
for script in customize.sh common.sh service.sh action.sh uninstall.sh; do
    install -m 0755 "$source_dir/$script" "$stage/$script"
done
install -m 0644 "$source_dir/sepolicy.rule" "$stage/sepolicy.rule"

if [[ -n "$APK" ]]; then
    apk_src=$(realpath "$APK")
    [[ -f "$apk_src" ]] || { echo "APK not found: $apk_src" >&2; exit 2; }
    mkdir -p "$stage/apk"
    install -m 0644 "$apk_src" "$stage/apk/meowz-ksu.apk"
fi

if [[ -n "$GEOX_DIR" ]]; then
    geox_src=$(realpath "$GEOX_DIR")
    [[ -d "$geox_src" ]] || { echo "GeoX dir not found: $geox_src" >&2; exit 2; }
    mkdir -p "$stage/geox"
    for db in "$geox_src"/*; do
        [[ -f "$db" ]] || continue
        install -m 0644 "$db" "$stage/geox/$(basename "$db")"
    done
fi

cat > "$stage/META-INF/com/google/android/update-binary" <<'EOF'
#!/sbin/sh
umask 022
ui_print() { echo "$1"; }
require_new_magisk() {
    ui_print "Please install KernelSU or Magisk v20.4+."
    exit 1
}
OUTFD=$2
ZIPFILE=$3
mount /data 2>/dev/null
[ -f /data/adb/magisk/util_functions.sh ] || require_new_magisk
. /data/adb/magisk/util_functions.sh
[ "$MAGISK_VER_CODE" -lt 20400 ] && require_new_magisk
install_module
exit 0
EOF
chmod 0755 "$stage/META-INF/com/google/android/update-binary"
printf '%s\n' '#MAGISK' > "$stage/META-INF/com/google/android/updater-script"
chmod 0644 "$stage/META-INF/com/google/android/updater-script"

epoch=${SOURCE_DATE_EPOCH:-315532800}
python3 - "$stage" "$out_zip" "$epoch" <<'PY'
from datetime import datetime, timezone
from pathlib import Path
import stat
import sys
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

stage = Path(sys.argv[1])
out_zip = Path(sys.argv[2])
epoch = int(sys.argv[3])
dt = datetime.fromtimestamp(epoch, tz=timezone.utc)
zip_dt = (max(dt.year, 1980), dt.month, dt.day, dt.hour, dt.minute, dt.second)

with ZipFile(out_zip, "w") as archive:
    for path in sorted(stage.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(stage).as_posix()
        assert not rel.startswith("system/"), f"zero-mount module must not contain {rel}"
        mode = stat.S_IMODE(path.stat().st_mode)
        info = ZipInfo(rel, date_time=zip_dt)
        info.create_system = 3
        info.external_attr = (0o100000 | mode) << 16
        archive.writestr(info, path.read_bytes(), compress_type=ZIP_DEFLATED)
PY

printf 'Created %s\n' "$out_zip"
