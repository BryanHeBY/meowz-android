#!/usr/bin/env bash
# Called last on the workflow's disposable emulator. No snapshot is saved.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted &&
   "$(adb get-serialno)" =~ ^emulator-[0-9]+$ && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 &&
   $# -gt 0 ]] || { echo "Requires GitHub-hosted disposable emulator and test classes" >&2; exit 1; }

pkg=io.github.bryanheby.meowz
results=mobile/build/outputs/androidTest-results/isolated-vpn
mkdir -p "$results"
bash tools/gradle-ci.sh -PTARGET_ABI=x86_64 -PCARGO_PROFILE=debug \
    :mobile:assembleStandardDebug :mobile:assembleStandardDebugAndroidTest

# Keep the emulator's adb transport, but give the test VPN no physical uplink.
# A synthetic network ID alone would not isolate the Full overlay's bootstrap.
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
wait_for_isolation() {
    local routes
    for attempt in {1..20}; do
        routes=$(adb shell 'ip -4 route show table all && ip -6 route show table all') || return 1
        # Android installs a permanent discard route in the dummy0 table.
        # Only that exact entry has no uplink. A route via a gateway, an old
        # TUN or any other interface must disappear before starting the case.
        if python3 -B tools/check_android_instrumentation.py --offline <<<"$routes"; then
            return 0
        fi
        sleep 1
    done
    echo "Guest still has a default route:" >&2
    grep '^default ' <<<"$routes" >&2
    return 1
}
wait_for_isolation

adb install -r -t mobile/build/outputs/apk/standard/debug/mobile-standard-debug.apk
adb install -r -t mobile/build/outputs/apk/androidTest/standard/debug/mobile-standard-debug-androidTest.apk
failed=0
for class in "$@"; do
    [[ "$class" =~ ^io\.github\.bryanheby\.meowz\.android\.[A-Za-z0-9_.]+Test$ ]]
    adb shell pm clear "$pkg" | grep -q Success
    # Only this test starts the VPN from Home. On API 33+ the first
    # connection launches a system notification dialog over the Compose UI.
    if [[ "$class" == *.AdaptiveProxyRuntimeTest ]]; then
        adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
    fi
    # Test-only VPN consent on this fresh CI guest. The tests still check
    # VpnService.prepare(), the current session and the actual kernel addresses.
    adb shell appops set "$pkg" ACTIVATE_VPN allow
    wait_for_isolation
    report="$results/${class##*.}.txt"
    echo "Running $class on isolated emulator"
    if ! timeout 200 adb shell am instrument -w -r -e class "$class" \
        -e tunAddressPlanSupported true -e profileMixedSupported true \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$report"; then
        failed=1
    fi
    # am instrument can exit 0 on assertion failure, assumption skip or a
    # missing class. Check each JUnit status and the runner's final count.
    if ! python3 -B tools/check_android_instrumentation.py "$class" "$report"; then
        failed=1
    fi
done
exit "$failed"
