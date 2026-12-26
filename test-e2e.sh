#!/usr/bin/env bash
#
# End-to-end test: meowz-android on Android emulator
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
EMULATOR="${EMULATOR:-/Volumes/Data/workspace/android/emulator/emulator}"
ADB="${ADB:-/Volumes/Data/workspace/android/platform-tools/adb}"
AVD="${AVD:-pixel8_meowz_android}"
# ABI splits are disabled (Helpers.kt), so the standard debug build emits a single
# mobile-standard-debug.apk regardless of -PTARGET_ABI. Matches test-e2e-http.sh.
APK="${APK:-$SCRIPT_DIR/mobile/build/outputs/apk/standard/debug/mobile-standard-debug.apk}"
SSSERVER="${SSSERVER:-ssserver}"
PKG="${PKG:-io.github.bryanheby.meowz}"
MAIN_ACTIVITY="${MAIN_ACTIVITY:-$PKG/io.github.bryanheby.meowz.android.MainActivity}"

SS_ADDR="0.0.0.0:8388"
SS_PASSWORD="testpassword123"
SS_METHOD="aes-256-gcm"
# Address the device uses to reach this host: 10.0.2.2 on the emulator's
# NAT, the host's LAN IP on a physical device.
SS_HOST_FROM_EMU="${SS_HOST_FROM_EMU:-10.0.2.2}"
SS_PORT=8388
SUB_PORT="${SUB_PORT:-8080}"
PROBE_HOST=vpn-smoke.test
PROBE_IP="${PROBE_IP:-$(python3 -c 'import socket; s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.0.2.1", 80)); print(s.getsockname()[0])')}"
SUB_DIR=$(mktemp -d "${TMPDIR:-/tmp}/meowz-e2e.XXXXXX")

SSSERVER_PID=""
HTTPD_PID=""
EMU_PID=""
LOGCAT_PID=""
LOGCAT_FILE="$SCRIPT_DIR/e2e-logcat.log"

cleanup() {
    echo ""
    echo "=== Cleanup ==="
    for pid_var in LOGCAT_PID SSSERVER_PID HTTPD_PID EMU_PID; do
        pid="${!pid_var}"
        if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
            echo "Killing $pid_var (PID $pid)"
            kill "$pid" 2>/dev/null || true
            wait "$pid" 2>/dev/null || true
        fi
    done
    rm -rf -- "$SUB_DIR"
    echo "Cleanup done."
}
trap cleanup EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }
info() { echo "--- $*"; }

ensure_emulator() {
    # Check emulator process is alive
    if [[ -n "$EMU_PID" ]] && ! kill -0 "$EMU_PID" 2>/dev/null; then
        fail "Emulator process died (PID $EMU_PID)"
    fi
    # Check adb sees the device
    local state
    if command -v timeout &>/dev/null; then
        state=$(timeout 5 "$ADB" get-state 2>&1 || echo "timeout")
    else
        state=$("$ADB" get-state 2>&1 || echo "timeout")
    fi
    if [[ "$state" != "device" ]]; then
        fail "Emulator not responding (adb state: $state)"
    fi
}

wait_for_boot() {
    info "Waiting for emulator to boot..."
    "$ADB" wait-for-device
    local n=0
    while [[ $n -lt 120 ]]; do
        # Check if emulator process is still alive
        if ! "$ADB" get-state 2>/dev/null | grep -q "device"; then
            if [[ $n -gt 10 ]]; then
                fail "Emulator process died during boot"
            fi
        fi
        local val
        val=$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')
        if [[ "$val" == "1" ]]; then
            info "Emulator booted."
            return 0
        fi
        sleep 2
        n=$((n + 2))
    done
    fail "Emulator did not boot within 120s"
}

screenshot() {
    local name="$1"
    "$ADB" shell screencap -p //sdcard/screen_${name}.png 2>/dev/null || true
    "$ADB" pull //sdcard/screen_${name}.png "$SCRIPT_DIR/screen_${name}.png" 2>/dev/null || true
    info "  Screenshot saved: screen_${name}.png"
}

# Step 1: Prerequisites
info "Step 1: Verify prerequisites"
command -v "$SSSERVER" &>/dev/null || [[ -f "$SSSERVER" ]] || fail "ssserver not found"
[[ -f "$APK" ]] || fail "APK not found at $APK"
[[ "${SKIP_EMULATOR_BOOT:-}" == "true" ]] || [[ -x "$EMULATOR" ]] || command -v "$EMULATOR" &>/dev/null || fail "Emulator not found"
[[ -x "$ADB" ]] || command -v "$ADB" &>/dev/null || fail "adb not found"
info "All prerequisites OK."

# Step 2: ssserver (plain SS, no plugin — meow-rs can't spawn v2ray-plugin on Android)
info "Step 2: Starting ssserver on $SS_ADDR ..."
"$SSSERVER" -v -s "$SS_ADDR" -k "$SS_PASSWORD" -m "$SS_METHOD" -U &
SSSERVER_PID=$!
sleep 1
kill -0 "$SSSERVER_PID" 2>/dev/null || fail "ssserver failed to start"
info "ssserver running (PID $SSSERVER_PID)"

# Step 3: Subscription HTTP server
info "Step 3: Starting subscription HTTP server on port $SUB_PORT ..."
cat > "$SUB_DIR/config.yaml" <<SUBEOF
mixed-port: 7890
mode: rule
log-level: info
allow-lan: false
hosts:
  $PROBE_HOST: $PROBE_IP
dns:
  enable: true
  use-hosts: true
  fake-ip-filter: [$PROBE_HOST]
  nameserver:
    - 114.114.114.114
proxies:
  - name: test-ss
    type: ss
    server: $SS_HOST_FROM_EMU
    port: $SS_PORT
    cipher: $SS_METHOD
    password: $SS_PASSWORD
proxy-groups:
  - name: Proxy
    type: select
    proxies:
      - test-ss
rules:
  - MATCH,test-ss
SUBEOF

printf '%s\n' 'meowz-android VPN HTTP probe' > "$SUB_DIR/vpn-probe.txt"
HTTPD_LOG="$SUB_DIR/httpd.log"
python3 -u -m http.server "$SUB_PORT" --directory "$SUB_DIR" >"$HTTPD_LOG" 2>&1 &
HTTPD_PID=$!
sleep 1
kill -0 "$HTTPD_PID" 2>/dev/null || fail "HTTP server failed to start"
info "Subscription HTTP server running (PID $HTTPD_PID)"

# Step 4: Boot emulator
if [[ "${SKIP_EMULATOR_BOOT:-}" == "true" ]]; then
    info "Step 4: Skipping emulator boot"
    "$ADB" wait-for-device
else
    info "Step 4: Booting emulator ($AVD) ..."
    "$EMULATOR" -avd "$AVD" -no-snapshot-load -no-audio -gpu auto &
    EMU_PID=$!
    info "Emulator PID: $EMU_PID"
    wait_for_boot
    sleep 5
    "$ADB" shell input keyevent KEYCODE_HOME
    sleep 2
fi

"$ADB" shell settings put global window_animation_scale 0
"$ADB" shell settings put global transition_animation_scale 0
"$ADB" shell settings put global animator_duration_scale 0

# Start logcat in background for real-time diagnostics
info "Starting background logcat -> $LOGCAT_FILE"
"$ADB" logcat -c 2>/dev/null || true
"$ADB" logcat -v threadtime > "$LOGCAT_FILE" 2>&1 &
LOGCAT_PID=$!

# Step 5: Install APK and tools
ensure_emulator
info "Step 5: Installing debug APK ..."
# adb on CI emulators intermittently drops its daemon ("Unable to connect to
# adb daemon on port: 5037") or returns DELETE_FAILED_INTERNAL_ERROR mid-run,
# which previously failed the whole suite on the very first install. Retry a
# few times, bouncing the adb server and re-confirming boot between attempts.
install_apk() {
    local attempt
    for attempt in 1 2 3; do
        "$ADB" uninstall "$PKG" >/dev/null 2>&1 || true
        if "$ADB" install -g "$APK"; then
            return 0
        fi
        # MIUI/HyperOS rejects adb installs (INSTALL_FAILED_USER_RESTRICTED);
        # rooted devices sidestep via `pm install` as root.
        if "$ADB" shell "su -c id" 2>/dev/null | grep -q "uid=0"; then
            # `//` escapes Git Bash path conversion — the remote arg must
            # reach adb as a literal /data/... path, not a Windows one.
            if "$ADB" push "$APK" //data/local/tmp/e2e.apk >/dev/null 2>&1 &&
               "$ADB" shell "su -c 'pm install -r -g /data/local/tmp/e2e.apk; rm -f /data/local/tmp/e2e.apk'" | grep -q Success; then
                return 0
            fi
        fi
        info "APK install attempt $attempt failed; restarting adb and retrying ..."
        "$ADB" kill-server >/dev/null 2>&1 || true
        "$ADB" start-server >/dev/null 2>&1 || true
        "$ADB" wait-for-device
        wait_for_boot
        sleep 3
    done
    return 1
}
install_apk || fail "APK install failed"
info "APK installed."

# No external binaries needed — tests use nc (netcat) built into Android

# Step 6: Configure subscription
info "Step 6: Configuring subscription..."
info "  Launching app to initialize databases..."
"$ADB" shell am start -W -n "$MAIN_ACTIVITY"
# Wait for Application.onCreate to actually create the Room database rather than
# assuming a fixed delay: `am start -W` reports "timeout" on a slow emulator and
# returns before the app has finished starting, and force-stopping too early
# leaves no databases/ directory for the seeding step below to write into.
info "  Waiting for the app to create its database..."
for i in $(seq 1 60); do
    if "$ADB" shell "run-as $PKG ls databases/meow.db" >/dev/null 2>&1; then
        info "  Database created after ${i}s"
        break
    fi
    sleep 1
done
screenshot "01_init"
"$ADB" shell am force-stop "$PKG"
sleep 2

info "  Creating database with subscription profile on host..."
SUB_YAML=$(cat "$SUB_DIR/config.yaml")

# Create a fresh Room database on the host with the correct schema.
# Schema must match core/schemas/io.github.bryanheby.meowz.android.database.PrivateDatabase/4.json —
# Room refuses to open a pre-packaged DB whose identity hash or column set drifts
# from the generated schema, and the process crashes in Application.onCreate().
rm -f /tmp/meow.db /tmp/meow.db-wal /tmp/meow.db-shm
sqlite3 /tmp/meow.db <<DBEOF
PRAGMA user_version = 4;
CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT);
INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42,'0ad45cbdd12706e49d09c67996a18e92');
CREATE TABLE IF NOT EXISTS clash_profile (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    name TEXT NOT NULL,
    url TEXT NOT NULL,
    yaml_content TEXT NOT NULL,
    selected INTEGER NOT NULL,
    last_updated INTEGER NOT NULL,
    tx INTEGER NOT NULL,
    rx INTEGER NOT NULL,
    selected_proxy TEXT NOT NULL,
    yaml_backup TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS daily_traffic (
    date TEXT NOT NULL,
    tx INTEGER NOT NULL,
    rx INTEGER NOT NULL,
    PRIMARY KEY(date)
);
INSERT INTO clash_profile (name, url, yaml_content, selected, last_updated, tx, rx, selected_proxy, yaml_backup)
-- last_updated is epoch MILLIseconds (SubscriptionService uses
-- System.currentTimeMillis()); seeding seconds here rendered as 1970-01-21.
VALUES ('Test Sub', 'http://$SS_HOST_FROM_EMU:$SUB_PORT/config.yaml', '$(echo "$SUB_YAML" | sed "s/'/''/g")', 1, $(( $(date +%s) * 1000 )), 0, 0, '', '');
DBEOF

info "  Verifying profile..."
sqlite3 /tmp/meow.db "SELECT id, name, selected FROM clash_profile;" | while IFS= read -r line; do
    info "    Profile: $line"
done

# Push to device — use run-as to place it in app's database dir.
# Exercise the legacy database path. PrivateDatabase keeps the old name so SQLite
# can recover its WAL and run the schema migrations together on first open.
"$ADB" push /tmp/meow.db //data/local/tmp/meow.db
"$ADB" shell "cat /data/local/tmp/meow.db | run-as $PKG sh -c 'cat > databases/mihomo.db'"
"$ADB" shell "run-as $PKG rm -f databases/mihomo.db-wal databases/mihomo.db-shm databases/meow.db databases/meow.db-wal databases/meow.db-shm"
"$ADB" shell rm -f //data/local/tmp/meow.db
info "  Subscription configuration done."

# Step 7: Enable VPN
ensure_emulator
info "Step 7: Enabling VPN..."

# Launch app with auto_connect=true intent extra — triggers VPN start once service reports Stopped
"$ADB" shell am start -W -n "$MAIN_ACTIVITY" --ez auto_connect true

# Wait for the Compose UI to render its first frame.
#
# The root sets Modifier.semantics { testTagsAsResourceId = true }, so the home
# screen's Modifier.testTag("home_root") surfaces as a resource-id in the
# uiautomator dump. Matching on that instead of on visible text keeps this check
# independent of locale and of any copy changes.
# On a fresh install the VPN consent dialog usually appears before the home
# screen finishes composing, and it owns the window uiautomator dumps — so
# accept either signal. Both mean the app launched and acted on auto_connect.
info "  Waiting for Compose UI to render..."
UI_READY=false
for i in $(seq 1 30); do
    # Delete first: /sdcard survives uninstall, so a failed dump would leave the
    # previous run's XML in place and we would match a screen from minutes ago.
    "$ADB" shell rm -f //sdcard/ui_dump.xml >/dev/null 2>&1 || true
    "$ADB" shell uiautomator dump //sdcard/ui_dump.xml >/dev/null 2>&1 || true
    UI_CHECK=$("$ADB" shell cat //sdcard/ui_dump.xml 2>/dev/null || true)
    if echo "$UI_CHECK" | grep -q 'resource-id="home_root"'; then
        UI_READY=true
        info "  Compose UI loaded (attempt $i)"
        break
    fi
    if echo "$UI_CHECK" | grep -q 'package="com.android.vpndialogs"'; then
        UI_READY=true
        info "  VPN consent dialog is up — app launched (attempt $i)"
        break
    fi
    sleep 1
done
if [[ "$UI_READY" != "true" ]]; then
    info "  WARNING: app UI not detected after 30s, proceeding anyway"
fi
screenshot "02_app_launched"

# Handle VPN consent dialog
info "  Checking for VPN consent dialog..."
VPN_ACCEPTED=false

# Helper: dump UI and find the VPN consent dialog's positive button.
# Taps it and returns 0. Returns 1 if no suitable button found.
try_dismiss_vpn_dialog() {
    # Clear both copies first. Neither /sdcard nor /tmp is cleaned between runs,
    # so a failed dump would otherwise leave us deciding based on a stale screen.
    "$ADB" shell rm -f //sdcard/ui_dump.xml >/dev/null 2>&1 || true
    rm -f /tmp/ui_dump.xml
    "$ADB" shell uiautomator dump //sdcard/ui_dump.xml >/dev/null 2>&1 || true
    "$ADB" pull //sdcard/ui_dump.xml /tmp/ui_dump.xml >/dev/null 2>&1 || true
    local ui_xml
    ui_xml=$(cat /tmp/ui_dump.xml 2>/dev/null || true)

    if [[ -z "$ui_xml" ]]; then
        info "  uiautomator dump returned empty"
        return 1
    fi

    info "  UI dump size: ${#ui_xml} bytes"
    cp /tmp/ui_dump.xml "$SCRIPT_DIR/ui_dump_vpn_dialog.xml" 2>/dev/null || true

    local tap_line
    tap_line=$(echo "$ui_xml" | tr '>' '\n' | grep -F 'resource-id="android:id/aerr_wait"' | head -1 || true)
    if [[ -n "$tap_line" ]]; then
        tap_bounds "$tap_line" "system ANR wait button"
        return 1
    fi

    # Only match buttons that belong to the VPN dialog (com.android.vpndialogs package)
    # Strategy 1: resource-id android:id/button1 (standard positive button)
    local ok_line
    ok_line=$(echo "$ui_xml" | tr '>' '\n' | grep -F 'resource-id="android:id/button1"' | head -1 || true)

    # Strategy 2: text match for OK/Allow/确定/允许 — only within vpndialogs package
    if [[ -z "$ok_line" ]]; then
        ok_line=$(echo "$ui_xml" | tr '>' '\n' | grep 'package="com.android.vpndialogs"' | grep -iE 'text="(OK|Ok|ok|Allow|ALLOW|Got it|GOT IT|Okay|OKAY|确定|允许)"' | head -1 || true)
    fi

    # No Strategy 3 — tapping arbitrary buttons is dangerous (can hit the app's own nav bar)

    if [[ -n "$ok_line" ]]; then
        tap_bounds "$ok_line" "VPN dialog button"
        return 0
    fi
    return 1
}

tap_bounds() {
    local line="$1"
    local label="$2"
    local bounds nums x1 y1 x2 y2 cx cy
    bounds=$(echo "$line" | grep -o 'bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' || true)
    [[ -n "$bounds" ]] || return 1
    nums=$(echo "$bounds" | grep -o '[0-9]*')
    x1=$(echo "$nums" | sed -n '1p'); y1=$(echo "$nums" | sed -n '2p')
    x2=$(echo "$nums" | sed -n '3p'); y2=$(echo "$nums" | sed -n '4p')
    cx=$(( (x1 + x2) / 2 )); cy=$(( (y1 + y2) / 2 ))
    info "  Tapping $label at ($cx, $cy)"
    "$ADB" shell input tap "$cx" "$cy"
}

# Wait for the VPN consent dialog to appear, then dismiss it
for i in $(seq 1 20); do
    ACTIVITIES=$("$ADB" shell dumpsys activity activities 2>/dev/null || true)
    if echo "$ACTIVITIES" | grep -qi "vpndialogs\|com.android.vpndialogs"; then
        info "  VPN consent dialog detected (attempt $i), accepting..."
        screenshot "03_vpn_dialog"
        sleep 1

        # Try to find and tap the OK button (up to 3 attempts for flaky dumps)
        for attempt in 1 2 3; do
            if try_dismiss_vpn_dialog; then
                # Button was tapped — wait for the dialog activity to finish
                sleep 3
                VPN_ACCEPTED=true
                break 2
            fi
            info "  No dialog button found on attempt $attempt, retrying..."
            sleep 1
        done

        screenshot "04_after_vpn_accept"
        break
    fi
    sleep 1
done

if [[ "$VPN_ACCEPTED" != "true" ]]; then
    info "  No VPN consent dialog (may already be approved)"
fi

# Step 8: Verify connectivity
ensure_emulator
info "Step 8: Verifying VPN connection..."
# Wait for the tunnel rather than sleeping a fixed amount. Bringing up the
# engine can take well over 30s on a cold or heavily loaded emulator, and a
# blind sleep turns that into a spurious "tun0 not found".
info "  Waiting for tun0 (up to ${TUN_WAIT_SECS:-60}s)..."
TUN_UP_AT=""
for i in $(seq 1 "${TUN_WAIT_SECS:-60}"); do
    if "$ADB" shell ip addr show tun0 2>/dev/null | grep -q "inet "; then
        info "  tun0 is up after ${i}s"
        TUN_UP_AT=$(date +%s)
        break
    fi
    sleep 1
done
sleep 3   # let the first flows settle once the interface exists
screenshot "05_vpn_status"

PASS=0
TOTAL=3
TEST_NAMES=()
TEST_RESULTS=()
TEST_DETAILS=()

ensure_emulator
info "  Test 1: tun0 interface..."
TUN_CHECK=$("$ADB" shell ip addr show tun0 2>&1 || true)
TEST_NAMES+=("TUN interface")
if echo "$TUN_CHECK" | grep -q "inet "; then
    TEST_RESULTS+=("PASS"); TEST_DETAILS+=("tun0 up"); PASS=$((PASS + 1))
else
    TEST_RESULTS+=("FAIL"); TEST_DETAILS+=("tun0 not found")
fi

# Check the literal-address HTTP fixture before querying its synthetic name.
# A prior DNS answer can attach that name to the same destination in the
# tunnel cache, but the host-side SS fixture has no resolver for *.test.
ensure_emulator
info "  Test 2: HTTP through the VPN..."
HTTP_START=$(date +%s)
HTTP_RAW_FILE="$SUB_DIR/http-response.txt"
HTTP_NC_RC=0
# Keep stdin open for the whole connect budget. The previous two-second EOF
# could truncate a slow response. A single request must reach the fixture.
"$ADB" shell "{ printf 'GET /vpn-probe.txt HTTP/1.0\r\nHost: $PROBE_IP:$SUB_PORT\r\nConnection: close\r\n\r\n'; sleep 8; } | nc -w 8 $PROBE_IP $SUB_PORT" \
    >"$HTTP_RAW_FILE" 2>"$SUB_DIR/http-error.txt" || HTTP_NC_RC=$?
HTTP_END=$(date +%s)
HTTP_STATUS=$(head -n 1 "$HTTP_RAW_FILE" | tr -d '\r')
HTTP_BYTES=$(wc -c < "$HTTP_RAW_FILE" | tr -d ' ')
HTTP_ELAPSED=$((HTTP_END - HTTP_START))
SINCE_TUN="unknown"
if [[ -n "$TUN_UP_AT" ]]; then
    SINCE_TUN="$((HTTP_START - TUN_UP_AT))s"
fi
TEST_NAMES+=("VPN HTTP response")
if [[ "$HTTP_NC_RC" == 0 && "$HTTP_STATUS" =~ ^HTTP/1\.[01]\ 200\  ]] &&
    sed '1,/^\r\{0,1\}$/d' "$HTTP_RAW_FILE" | cmp -s - "$SUB_DIR/vpn-probe.txt" &&
    grep -Fq '"GET /vpn-probe.txt HTTP/1.0" 200 ' "$HTTPD_LOG"; then
    TEST_RESULTS+=("PASS"); TEST_DETAILS+=("local fixture returned"); PASS=$((PASS + 1))
else
    TEST_RESULTS+=("FAIL"); TEST_DETAILS+=("rc=$HTTP_NC_RC status=${HTTP_STATUS:-none} len=$HTTP_BYTES")
    info "  HTTP probe diagnostics: nc_rc=$HTTP_NC_RC elapsed=${HTTP_ELAPSED}s since_tun_up=$SINCE_TUN status='${HTTP_STATUS:-none}' bytes=$HTTP_BYTES"
    head -n 5 "$SUB_DIR/http-error.txt" | sed 's/^/    /' || true
    info "  HTTP raw response (first 20 lines):"
    head -n 20 "$HTTP_RAW_FILE" | sed 's/^/    /' || true
    info "  Fixture HTTP server log (matching /vpn-probe.txt):"
    grep -n "vpn-probe" "$HTTPD_LOG" | sed 's/^/    /' || info "    (no /vpn-probe.txt request received by fixture server)"
    info "  Fixture HTTP server tail:"
    tail -n 20 "$HTTPD_LOG" | sed 's/^/    /' || true
    info "  Recent proxy/tunnel logcat lines:"
    grep -iE "vpn-smoke|vpn-probe|test-ss|MATCH|dial" "$LOGCAT_FILE" | tail -n 20 | sed 's/^/    /' || true
fi

ensure_emulator
info "  Test 3: DNS resolution..."
DNS_OUT=$("$ADB" shell "ping -c 1 -W 5 $PROBE_HOST 2>&1" || true)
TEST_NAMES+=("DNS resolution")
if grep -Fq "PING $PROBE_HOST ($PROBE_IP)" <<< "$DNS_OUT"; then
    TEST_RESULTS+=("PASS"); TEST_DETAILS+=("$PROBE_HOST resolved"); PASS=$((PASS + 1))
else
    TEST_RESULTS+=("FAIL"); TEST_DETAILS+=("expected $PROBE_IP")
fi

# Stop logcat collection
if [[ -n "$LOGCAT_PID" ]] && kill -0 "$LOGCAT_PID" 2>/dev/null; then
    kill "$LOGCAT_PID" 2>/dev/null || true
    wait "$LOGCAT_PID" 2>/dev/null || true
    LOGCAT_PID=""
fi

# Print results table
echo ""
echo "+-----+--------------------+--------+------------------------+"
echo "| #   | Test               | Result | Details                |"
echo "+-----+--------------------+--------+------------------------+"
for i in $(seq 0 $((TOTAL - 1))); do
    printf "| %-3s | %-18s | %-6s | %-22s |\n" \
        "$((i + 1))" "${TEST_NAMES[$i]}" "${TEST_RESULTS[$i]}" "${TEST_DETAILS[$i]}"
done
echo "+-----+--------------------+--------+------------------------+"
printf "| %-55s |\n" "$PASS/$TOTAL passed"
echo "+-----+--------------------+--------+------------------------+"

echo ""
if [[ $PASS -eq $TOTAL ]]; then
    info "Relevant logcat (VPN/meowz-android):"
    grep -iE "meowz-android|meowz|vpn|tun" "$LOGCAT_FILE" | tail -30 || true
    echo "  ALL TESTS PASSED"
    echo "  Full logcat: $LOGCAT_FILE"
    exit 0
else
    info "Relevant logcat (VPN/meowz-android):"
    grep -iE "meowz-android|meowz|vpn|tun" "$LOGCAT_FILE" | tail -50 || true
    echo "  SOME TESTS FAILED"
    echo "  Full logcat: $LOGCAT_FILE"
    exit 1
fi
