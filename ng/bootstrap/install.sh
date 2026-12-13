#!/usr/bin/env bash
#
# Pushes the tekit APK and runs the shell-side bootstrap helper (uid 2000) on the device.
#
# The helper writes the self APP_INFO row through the vendor engineering mode as uid 1000,
# installs the App, grants its AppOp and accessibility settings, starts it and removes the pushed
# APK. Starting teksystemd is the App's job; this script never runs the engineering-mode command
# that launches the daemon.

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REMOTE_APK="/data/local/tmp/tekit-bootstrap.apk"
APK="${1:-$SCRIPT_DIR/../app/build/outputs/apk/debug/app-debug.apk}"

if ! command -v adb >/dev/null 2>&1; then
    echo "adb is not in PATH" >&2
    exit 1
fi

if [[ ! -f "$APK" ]]; then
    echo "APK not found: $APK" >&2
    echo "usage: $0 [path/to/app-debug.apk]" >&2
    exit 1
fi

cleanup() {
    adb shell rm -f "$REMOTE_APK" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "pushing $APK to $REMOTE_APK"
adb push "$APK" "$REMOTE_APK"

echo "running app.tekit.adb.BootstrapMain"
adb shell CLASSPATH="$REMOTE_APK" app_process /system/bin \
    --nice-name=tekbootstrap app.tekit.adb.BootstrapMain "$REMOTE_APK"
