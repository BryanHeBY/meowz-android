#!/usr/bin/env bash
# Stage only an APK verified during this invocation.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
profile=${1:-debug}
edition=${2:-standard}
usage() {
    echo "Usage: $0 [debug|release] [standard|lite|ksu|rusttier] [Gradle options...]" >&2
    exit 2
}
[[ "$profile" == debug || "$profile" == release ]] || usage
if (( $# >= 2 )); then shift 2; else set --; fi
case "$edition" in
    standard) flavor=standard; flags=(-PZEROTIER=true -PRUSTTIER_PRIVATE_TRIAL=false -PTARGET_ABI=arm64) ;;
    lite)
        [[ "$profile" == release ]] || { echo "Lite requires the shrunk Release build" >&2; exit 2; }
        flavor=standard
        flags=(-PMEOWZ_LITE_PACKAGE=true -PZEROTIER=false -PRUSTTIER_PRIVATE_TRIAL=false -PTARGET_ABI=arm64)
        ;;
    rusttier) flavor=standard; flags=(-PZEROTIER=false -PRUSTTIER_PRIVATE_TRIAL=true -PTARGET_ABI=arm64) ;;
    ksu) flavor=ksu; flags=(-PRUSTTIER_PRIVATE_TRIAL=false) ;;
    *) usage ;;
esac
variant="${flavor}${profile^}"
invocation=$(python3 -c 'import uuid; print(uuid.uuid4())')
./gradlew ":mobile:assemble${variant^}" "$@" "${flags[@]}" \
    "-PCARGO_PROFILE=$profile" "-PMEOWZ_APK_INVOCATION=$invocation"
python3 tools/android_artifact.py stage --edition "$edition" --profile "$profile" \
    --directory "mobile/build/outputs/apk/$flavor/$profile" \
    --receipt "mobile/build/reports/apk/$variant.json" \
    --invocation "$invocation" --output "build/editions/$profile"
