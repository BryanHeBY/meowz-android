#!/usr/bin/env bash
# The ordinary UI and the real VPN scenarios share a disposable API 35 guest,
# never an app process. The VPN scenarios run last, with both radios offline.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted &&
   "$(adb get-serialno)" =~ ^emulator-[0-9]+$ && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] ||
    { echo "Requires the GitHub Actions emulator" >&2; exit 1; }

args=(-PTARGET_ABI=x86_64 -PCARGO_PROFILE=debug)
app=io.github.bryanheby.meowz.android
proxies=$app.ui.screens.proxies
standard="$app.MixedListenerNavigationTest,$app.ConfigurationOverrideNavigationTest,$proxies.AdaptiveProxyScreenTest,$proxies.SelectorDelayAcceptanceTest"
ksu="$app.KsuConnectionAcceptanceTest,$app.MixedListenerNavigationTest"
vpn=("$app.LocalTunAddressPlanTest" "$app.ProfileMixedListenerTest"
     "$proxies.AdaptiveProxyRuntimeTest" "$app.ui.screens.zerotier.FullOverlayNetworkTest")
excluded=$(IFS=,; echo "${vpn[*]}")

# Keep each runner's class filter and fixture flags local to its own invocation.
# An assertion in Standard must not suppress KSU's independent result (or vice versa).
failed=0
bash tools/gradle-ci.sh "${args[@]}" :core:connectedDebugAndroidTest || failed=1
bash tools/gradle-ci.sh "${args[@]}" :mobile:connectedStandardDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.notClass=$excluded" \
    -Pandroid.testInstrumentationRunnerArguments.isolatedSelectorFixture=true || failed=1
bash tools/gradle-ci.sh "${args[@]}" :mobile:connectedKsuDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.ksuFixture=missing || failed=1

# The selector test deliberately injects a controller generation. Give every
# VPN case its own clean Standard installation, session and preference store.
bash tools/ci-android-vpn.sh "${vpn[@]}" || failed=1
if (( failed )); then
    exit 1
fi

# A green Gradle task alone can mean that the runner selected zero tests or
# that a fixture assumption skipped the only test. Require actual results.
python3 - "$standard,$ksu" "$app.ui.screens.trafficdetails.TrafficDetailsScreenTest" "$app.MixedListenerNavigationTest" <<'PY'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

expected = set(sys.argv[1].split(","))
ran = set()
ledger = {edition: set() for edition in ("standard", "ksu")}
listener_ledger = {edition: set() for edition in ("standard", "ksu")}
for report in Path(".").glob("*/build/outputs/androidTest-results/connected/**/TEST-*.xml"):
    for test in ET.parse(report).iter("testcase"):
        if any(test.find(state) is not None for state in ("skipped", "error", "failure")):
            raise SystemExit(f"UI acceptance not passed: {test.attrib}")
        ran.add(test.get("classname"))
        for class_name, class_ledger in ((sys.argv[2], ledger), (sys.argv[3], listener_ledger)):
            if test.get("classname") == class_name:
                for edition, cases in class_ledger.items():
                    if edition in report.as_posix().lower():
                        cases.add(test.get("name"))
if not expected.issubset(ran):
    raise SystemExit(f"Missing device results for {sorted(expected - ran)}")
if len(ledger["ksu"]) < 3 or ledger["standard"] != ledger["ksu"]:
    raise SystemExit(f"Both editions must exercise the shared traffic UI: {ledger}")
if not all("listenerControlsAreOnTheDirectConfigurationOverridePage" in cases
           for cases in listener_ledger.values()):
    raise SystemExit(f"Missing direct listener navigation acceptance in both editions: {listener_ledger}")
print("Verified listener navigation (Standard live model and KSU missing fixture):", listener_ledger)
print("Verified traffic UI in both editions:", sorted(ledger["ksu"]))
print("Verified UI test classes:", sorted(ran))
PY
