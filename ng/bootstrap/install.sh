#!/usr/bin/env bash
set -euo pipefail

# First deployment. The companion App is installed by the shell domain; the uid-1000 daemon is
# started later by the App's accessibility service.
APK="${1:-$(dirname "$0")/../app/build/outputs/apk/debug/app-debug.apk}"
PACKAGE="app.tekit"
SERVICE="$PACKAGE/$PACKAGE.EngineerModeActivationService"

if [[ ! -f "$APK" ]]; then
    echo "APK not found: $APK" >&2
    exit 1
fi

adb install -r -d "$APK"

# Preserve any accessibility services the user already enabled.
current="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ -z "$current" || "$current" == "null" ]]; then
    updated="$SERVICE"
else
    updated="$current:$SERVICE"
fi
adb shell settings put secure enabled_accessibility_services "$updated"
adb shell settings put secure accessibility_enabled 1

adb shell am start -n "$PACKAGE/.MainActivity"
echo "bootstrap complete; open the App and press 激活 daemon"
