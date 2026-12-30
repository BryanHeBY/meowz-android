#!/usr/bin/env bash
set -euo pipefail

bundle=$(realpath "${1:?Pass the extracted MeowZ bundle}")
ndk=$(realpath "${2:?Pass the Android NDK directory}")
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

cat > "$work/bridge.c" <<'C'
#include <jni.h>
#include <meowz_ffi.h>

// Link the same public entry points the Android adapter needs to negotiate
// the Full C ABI. Fail loading if the packaged library has the wrong ABI.
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm;
    (void)reserved;
    const uint64_t capabilities = MEOWZ_CAP_FD | MEOWZ_CAP_PACKETS |
        MEOWZ_CAP_CONFIG_DIAGNOSTICS | MEOWZ_CAP_DNS_UPDATE | MEOWZ_CAP_RAW_DNS |
        MEOWZ_CAP_HISTORY | MEOWZ_CAP_NETWORK_EVENTS | MEOWZ_CAP_CONNECTION_OWNER |
        MEOWZ_CAP_DASHBOARD_CONTROLLER | MEOWZ_CAP_DNS_VALIDATION;
    if (meowz_abi_version() >> 16 != 1 ||
        (meowz_capabilities() & capabilities) != capabilities) {
        return JNI_ERR;
    }
    return meowz_native_version() ? JNI_VERSION_1_6 : JNI_ERR;
}
C

mapfile -t abis < <(python3 - "$bundle/manifest.json" <<'PYABI'
import json,sys
m=json.load(open(sys.argv[1]))
abis=m["abis"]
if not abis or len(set(abis))!=len(abis) or any(x not in ("arm64-v8a","armeabi-v7a","x86","x86_64") for x in abis):
    raise SystemExit("Invalid bundle ABI set")
print("\n".join(abis))
PYABI
)
(( ${#abis[@]} > 0 ))
for abi in "${abis[@]}"; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        armeabi-v7a) target=armv7a-linux-androideabi ;;
        x86) target=i686-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
    esac

    library="$work/libmeowz_android_ffi.so"
    "$toolchain/${target}24-clang" -fPIC -shared -Wall -Wextra -Werror \
        -Wl,--no-undefined -Wl,-z,max-page-size=16384 \
        -I"$bundle/include" "$work/bridge.c" \
        -L"$bundle/jniLibs/$abi" -lmeowz_ffi -o "$library"
    "$toolchain/llvm-readelf" -d "$library" > "$work/dynamic.txt"
    grep -q 'NEEDED.*\[libmeowz_ffi\.so\]' "$work/dynamic.txt"
    printf '%s\n' "Linked the MeowZ Android Full release for $abi"
done
