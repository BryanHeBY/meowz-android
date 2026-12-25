#!/usr/bin/env bash
set -euo pipefail

edition=$1
output=$2
apk=mobile/build/outputs/apk/standard/release/mobile-standard-release-unsigned.apk
bt="$ANDROID_HOME/build-tools/36.0.0"

case "$edition" in
    arm64-v8a) abis=(arm64-v8a) ;;
    universal) abis=(arm64-v8a armeabi-v7a x86 x86_64) ;;
    *) exit 2 ;;
esac

mkdir -p "$output"
python3 tools/verify-android-edition.py full "$apk" --aapt "$bt/aapt" --release --abis "${abis[@]}"
badging=$("$bt/aapt" dump badging "$apk")
[[ "$badging" == *"versionCode='$VERSION_CODE' versionName='$VERSION'"* ]] || {
    echo "::error::APK version does not match $VERSION ($VERSION_CODE)."
    exit 1
}
"$bt/zipalign" -P 16 -f 4 "$apk" "$output/$edition.apk"
"$bt/zipalign" -c -P 16 4 "$output/$edition.apk"
