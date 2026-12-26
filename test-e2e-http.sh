#!/usr/bin/env bash
# Standalone HTTP-outbound test. CI exercises this same branch alongside SS
# in one installation of the standard APK on a disposable emulator.
set -euo pipefail
export E2E_OUTBOUND=http
exec "$(dirname "$0")/test-e2e.sh" "$@"
