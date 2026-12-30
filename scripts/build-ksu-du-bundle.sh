#!/usr/bin/env bash
# Optional second packaging lane: one freshly built standalone KSU bundle,
# same APK/daemon split into a thin base and an unsigned DU signing input.
# No DU production key is read, generated, enrolled or uploaded here.
set -euo pipefail
repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
out=${OUT_DIR:?Set a new OUT_DIR}
key_id=${DU_KEY_ID:?Set operator-selected DU_KEY_ID}
[[ ! -e "$out" && ! -L "$out" ]] || { echo "OUT_DIR must be new" >&2; exit 1; }
mkdir -m700 "$out"
out=$(realpath "$out")
mkdir -m700 "$out/native"
# Standalone APK signing is delegated unchanged to the existing builder.
# Explicitly require operator-supplied APK signing configuration so this
# entry point never accidentally signs a release with a default debug key.
: "${KEYSTORE_PATH:?Provide authorized APK signing configuration}"
VERSION="${VERSION:-1.0.0}" OUT_DIR="$out/native" MODULE_VERSION_CODE_FROM_APK=1   bash "$repo/scripts/build-ksu-bundle.sh"
mapfile -t zips < <(find "$out/native" -maxdepth 1 -type f -name 'meowz-ksu-module-*.zip' -print)
[[ ${#zips[@]} == 1 ]]
source_zip=${zips[0]}
sha=$(sha256sum "$source_zip"); sha=${sha%% *}
python3 "$repo/packaging/android-kernelsu/build-du-bundle.py" prepare     --source-zip "$source_zip" --expected-sha256 "$sha" --key-id "$key_id"     --out "$out/du-prepared"
printf 'Prepared exact dual packaging, DU signature still required: %s\n' "$out"
