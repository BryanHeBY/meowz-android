#!/usr/bin/env bash
set -euo pipefail

edition=$1
output=$2
apk=mobile/build/outputs/apk/standard/release/mobile-standard-release-unsigned.apk
bt="$ANDROID_HOME/build-tools/36.0.0"
version="$VERSION"
version_code="$VERSION_CODE"

case "$edition" in
    arm64-v8a) abis=(arm64-v8a) ;;
    lite-arm64-v8a)
        # build-editions.sh verified the output and its fresh receipt.
        apk=build/editions/release/meowz-android-lite-arm64-v8a-release-unsigned.apk
        version="$VERSION-lite"
        version_code=$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["versionCode"])' "${apk%.apk}.json")
        [[ "$version_code" =~ ^[1-9][0-9]*$ ]] && (( version_code >= VERSION_CODE ))
        ;;
    ksu)
        apk=mobile/build/outputs/apk/ksu/release/mobile-ksu-release-unsigned.apk
        version="$VERSION-ksu"
        python3 tools/verify-android-edition.py ksu "$apk" --aapt "$bt/aapt" --release
        ;;
    *) exit 2 ;;
esac

mkdir -p "$output"
if [[ "$edition" == arm64-v8a ]]; then
    python3 tools/verify-android-edition.py full "$apk" --aapt "$bt/aapt" --release --abis "${abis[@]}"
fi
badging=$("$bt/aapt" dump badging "$apk")
[[ "$badging" == *"versionCode='$version_code' versionName='$version'"* ]] || {
    echo "::error::APK version does not match $version ($version_code)."
    exit 1
}
"$bt/zipalign" -P 16 -f 4 "$apk" "$output/$edition.apk"
"$bt/zipalign" -c -P 16 4 "$output/$edition.apk"
