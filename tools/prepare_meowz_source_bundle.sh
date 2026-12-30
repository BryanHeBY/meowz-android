#!/usr/bin/env bash
# Build the exact public Core source pin. Never substitute a mutable release.
set -euo pipefail
cd -- "$(dirname -- "$(dirname -- "$0")")"
abi=${1:?usage: prepare_meowz_source_bundle.sh ABI}
case "$abi" in
    arm64-v8a) target=aarch64-linux-android ;;
    x86_64) target=x86_64-linux-android ;;
    *) echo "Unsupported hosted Core ABI: $abi" >&2; exit 2 ;;
esac
commit=$(sed -n 's/^meowzDev=//p' gradle/android-upstreams.properties)
[[ $commit =~ ^[0-9a-f]{40}$ ]] || exit 1
# Hosted runners may export ANDROID_NDK_HOME for their default, differently
# versioned NDK. Prefer the exact SDK package installed by our workflow.
if [[ -n "${ANDROID_HOME:-}" ]]; then
    ndk="$ANDROID_HOME/ndk/28.2.13676358"
else
    ndk="${ANDROID_NDK_HOME:?Set ANDROID_HOME or exact ANDROID_NDK_HOME}"
fi
if [[ ! -f "$ndk/source.properties" ]] ||
    ! grep -Fxq 'Pkg.Revision = 28.2.13676358' "$ndk/source.properties"; then
    printf 'Expected NDK 28.2.13676358 at %s\n' "$ndk" >&2
    exit 1
fi
printf 'Verified NDK 28.2.13676358 at %s\n' "$ndk"
export ANDROID_NDK_HOME="$ndk"
# Same CMake and digest used by Core's official Android CI.
root="$PWD"
out="$root/build/meowz-source-bundle/$abi"
mkdir -p "$out"
work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/mz-core-source.XXXXXXXX")
cleanup() { rm -rf -- "$work"; }
trap cleanup EXIT
cmake_archive=cmake-4.5.1-linux-x86_64.tar.gz
curl --fail --silent --show-error --location --retry 3 \
    --output "$work/$cmake_archive" "https://github.com/Kitware/CMake/releases/download/v4.5.1/$cmake_archive"
printf '%s  %s\n' 83b71181fb62b4fe8f26067a9321448572e7a43bd04ff6c7f54a24c33698f16d "$work/$cmake_archive" | sha256sum -c
tar -xzf "$work/$cmake_archive" -C "$work"
export PATH="$work/${cmake_archive%.tar.gz}/bin:$PATH"
git init -q "$work/core"
git -C "$work/core" fetch --depth=1 https://github.com/BryanHeBY/MeowZ.git "$commit"
git -C "$work/core" checkout --detach FETCH_HEAD
[[ $(git -C "$work/core" rev-parse HEAD) == "$commit" ]]
export CARGO_TARGET_DIR="$work/target"
(
    cd "$work/core"
    # Core has its own pinned rust-toolchain. Install the Android target for
    # that toolchain, not the Android repository's active runner toolchain.
    rustup target add "$target"
    rustc --version
    target_libdir=$(rustc --print target-libdir --target "$target")
    if ! compgen -G "$target_libdir/libcore-*.rlib" >/dev/null; then
        printf 'Pinned Core toolchain has no libcore for %s in %s\n' "$target" "$target_libdir" >&2
        exit 1
    fi
    bash scripts/release/build-android-ffi.sh "$abi" "$work/incoming"
)
python3 tools/package_meowz_arm64.py --meowz "$work/core" --commit "$commit" \
    --ndk "$ndk" --abi "$abi" --source-pin "$work/incoming" "$out" > "$out/source-pin.properties"
archive=$(find "$out" -maxdepth 1 -name 'meowz-android-ffi-*.zip' -type f)
[[ -f $archive && $(printf '%s\n' "$archive" | wc -l) == 1 ]]
printf 'ORG_GRADLE_PROJECT_MEOWZ_SOURCE_BUNDLE_PIN=%s\n' "$out/source-pin.properties" >> "${GITHUB_ENV:?}"
printf 'ORG_GRADLE_PROJECT_MEOWZ_ANDROID_ZIP=%s\n' "$archive" >> "$GITHUB_ENV"
