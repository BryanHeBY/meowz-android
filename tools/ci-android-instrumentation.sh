#!/usr/bin/env bash
# Use the workflow's single disposable API 35 guest. No VPN consent,
# controller credentials, root daemon or live RustTier peers are required.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ ${GITHUB_ACTIONS:-} == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] ||
    { echo "Requires the GitHub Actions emulator" >&2; exit 1; }

args=(-PTARGET_ABI=x86_64 -PCARGO_PROFILE=debug)
app=io.github.bryanheby.meowz.android
proxies=$app.ui.screens.proxies
standard="$app.ConfigurationOverrideNavigationTest,$proxies.AdaptiveProxyScreenTest,$proxies.SelectorDelayAcceptanceTest"
ksu="$app.KsuConnectionAcceptanceTest"

# Keep each runner's class filter and fixture flags local to its own invocation.
# An assertion in Standard must not suppress KSU's independent result (or vice versa).
failed=0
bash tools/gradle-ci.sh "${args[@]}" :core:connectedDebugAndroidTest || failed=1
bash tools/gradle-ci.sh "${args[@]}" :mobile:connectedStandardDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.class=$standard" \
    -Pandroid.testInstrumentationRunnerArguments.isolatedSelectorFixture=true || failed=1
bash tools/gradle-ci.sh "${args[@]}" :mobile:connectedKsuDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.class=$ksu" \
    -Pandroid.testInstrumentationRunnerArguments.ksuFixture=missing || failed=1
if (( failed )); then
    exit 1
fi

# A green Gradle task alone can mean that the runner selected zero tests or
# that a fixture assumption skipped the only test. Require actual results.
python3 - "$standard,$ksu" <<'PY'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

expected = set(sys.argv[1].split(","))
ran = set()
for report in Path("mobile/build/outputs/androidTest-results/connected").rglob("TEST-*.xml"):
    for test in ET.parse(report).iter("testcase"):
        if test.get("classname") in expected:
            if any(test.find(state) is not None for state in ("skipped", "error", "failure")):
                raise SystemExit(f"UI acceptance not passed: {test.attrib}")
            ran.add(test.get("classname"))
if ran != expected:
    raise SystemExit(f"Missing device results for {sorted(expected - ran)}")
print("Verified UI test classes:", sorted(ran))
PY
