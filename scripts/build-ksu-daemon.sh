#!/usr/bin/env bash
# Reproducible NDK cross-compile script for `meowz-daemon` (`aarch64-linux-android`).
set -euo pipefail

REPO_ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
MANIFEST="$REPO_ROOT/ksu-daemon/Cargo.toml"
PROFILE="${PROFILE:-release}"
CARGO_FLAGS=(--manifest-path "$MANIFEST" --target aarch64-linux-android)
if [[ "${CARGO_OFFLINE:-0}" == "1" ]]; then
    CARGO_FLAGS+=(--offline)
fi
if [[ "${CARGO_LOCKED:-0}" == "1" ]]; then
    CARGO_FLAGS+=(--locked)
fi
if [[ "$PROFILE" == "release" ]]; then
    CARGO_FLAGS+=(--release)
fi
CARGO_FLAGS+=("$@")

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -f "$REPO_ROOT/local.properties" ]]; then
        sdk_dir=$(awk -F= '/^sdk\.dir=/{print $2; exit}' "$REPO_ROOT/local.properties" | tr -d '\r')
        if [[ -n "$sdk_dir" && -d "$sdk_dir/ndk" ]]; then
            ANDROID_NDK_HOME=$(find "$sdk_dir/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
        fi
    fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "ANDROID_NDK_HOME is not set and could not be discovered from local.properties" >&2
    exit 1
fi

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
[[ -d "$TOOLCHAIN" ]] || { echo "NDK toolchain not found: $TOOLCHAIN" >&2; exit 1; }

export ANDROID_NDK_HOME
export LIBCLANG_PATH="$TOOLCHAIN/lib"
export BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android="--target=aarch64-linux-android24 --sysroot=$TOOLCHAIN/sysroot -D__ANDROID_API__=24"
export CC_aarch64_linux_android="$TOOLCHAIN/bin/aarch64-linux-android24-clang"
export CXX_aarch64_linux_android="$TOOLCHAIN/bin/aarch64-linux-android24-clang++"
export AR_aarch64_linux_android="$TOOLCHAIN/bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/bin/aarch64-linux-android24-clang"
export BORING_BSSL_RUST_CPPLIB=c++_static
if command -v ninja >/dev/null 2>&1; then
    export CMAKE_GENERATOR="${CMAKE_GENERATOR:-Ninja}"
fi
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$REPO_ROOT/ksu-daemon/target}"

cargo build "${CARGO_FLAGS[@]}"
echo "Built $CARGO_TARGET_DIR/aarch64-linux-android/$PROFILE/meowz-daemon"
