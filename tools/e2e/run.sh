#!/usr/bin/env bash
# End-to-end chain on the tekit36 emulator: teksystemd starts tekrootd through a fake cmd_skt
# service, the App attaches over the bridge provider, and the network module answers through the VPN.
set -uo pipefail

repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
avd=tekit36
serial=emulator-${TEKIT_EMULATOR_PORT:-5556}
app=app.tekit
runner=$app.test/androidx.test.runner.AndroidJUnitRunner
tests=$app.e2e
image='system-images;android-36;google_apis;x86_64'
failures=0

die() { echo "ERROR: $*" >&2; exit 1; }

sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-${LOCALAPPDATA:+$LOCALAPPDATA/Android/Sdk}}}
[[ -n $sdk ]] || die "Set ANDROID_SDK_ROOT to the Android SDK."
suffix=
manager_suffix=
gradle=./gradlew
windows=0
java_home=
case $(uname -s) in
MINGW*|MSYS*|CYGWIN*)
    windows=1
    export MSYS_NO_PATHCONV=1
    sdk=$(cygpath -u "$sdk")
    suffix=.exe
    manager_suffix=.bat
    gradle=./gradlew.bat
    java_home='C:/Program Files/Android/Android Studio/jbr'
    export JAVA_HOME="$java_home"
    ;;
esac
adb_bin="$sdk/platform-tools/adb$suffix"
emulator="$sdk/emulator/emulator$suffix"
avdmanager="$sdk/cmdline-tools/latest/bin/avdmanager$manager_suffix"
[[ $# == 0 || ( $# == 1 && $1 == --no-build ) ]] || die "Usage: bash tools/e2e/run.sh [--no-build]"

mkdir -p "$repo/develop/tmp" || die "Cannot create evidence directory."
logs=$(mktemp -d "$repo/develop/tmp/tekit-e2e.XXXXXX") || die "Cannot allocate evidence directory."
echo "Emulator $serial, evidence $logs"
adb() { "$adb_bin" -s "$serial" "$@"; }
host_path() {
    if (( windows )); then cygpath -w "$1"; else printf '%s\n' "$1"; fi
}

boot() {
    local name deadline port
    name=$(adb emu avd name 2>/dev/null | tr -d '\r' | sed -n '1p')
    if [[ -z $name ]]; then
        # A previous run may have left the same AVD on another port; only one instance may run.
        while read -r serial_line state; do
            [[ $serial_line == emulator-* && $state == device ]] || continue
            other_name=$("$adb_bin" -s "$serial_line" emu avd name 2>/dev/null | tr -d '\r' | sed -n '1p')
            if [[ $other_name == "$avd" ]]; then
                echo "Stopping stale $avd on $serial_line"
                "$adb_bin" -s "$serial_line" emu kill >/dev/null 2>&1 || true
            fi
        done < <("$adb_bin" devices | sed -n 's/^\([^[:space:]]*\)[[:space:]]\+\([a-z]*\)$/\1 \2/p')
        sleep 3
        if ! "$emulator" -list-avds | tr -d '\r' | grep -Fxq "$avd"; then
            printf 'no\n' | "$avdmanager" create avd --name "$avd" --package "$image" || return 1
        fi
        port=${serial#emulator-}
        nohup "$emulator" -avd "$avd" -no-window -no-audio -no-boot-anim \
            -gpu swiftshader_indirect -no-snapshot -port "$port" \
            </dev/null >"$logs/emulator.log" 2>&1 &
    elif [[ $name != "$avd" ]]; then
        die "$serial belongs to $name. Set TEKIT_EMULATOR_PORT to a free port."
    fi
    deadline=$((SECONDS + 240))
    while (( SECONDS < deadline )); do
        if [[ $(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; then
            name=$(adb emu avd name | tr -d '\r' | sed -n '1p')
            [[ $name == "$avd" ]] || die "Unexpected AVD $name on $serial."
            adb root || return 1
            while (( SECONDS < deadline )); do
                [[ $(adb shell id -u 2>/dev/null | tr -d '\r') == 0 ]] && return 0
                sleep 1
            done
            return 1
        fi
        sleep 1
    done
    return 1
}

boot || die "$avd did not boot with root adbd."
# The target device runs SELinux permissive; mirror that so only UID/DAC/Capability matter.
adb shell setenforce 0 >/dev/null 2>&1 || true
trap 'adb logcat -d -v threadtime -s teksystemd teksystemd-rootd teksystemd-bootstrap teksystemd-permissions teksystemd-update teksystemd-bridge tekrootd tekvpn tek-mihomo MitmServer SystemdConnection AndroidRuntime >"$logs/logcat.log" 2>&1' EXIT
if [[ $# == 0 ]]; then
    (cd "$repo/android" && "$gradle" :app:assembleDebug :app:assembleDebugAndroidTest) \
        >"$logs/build.log" 2>&1 || die "Gradle failed. See $logs/build.log."
fi

daemon_names='^(teksystemd|tekrootd|tekfiled|tekmdmstored|tekmdmserviced|fake-cmd-skt)$'
kill_daemon() {
    local pids
    pids=$(adb shell "pidof $1 || true" | tr -d '\r') || return 1
    [[ -z $pids ]] || adb shell "kill -9 $pids" >/dev/null
}

no_daemons() {
    local processes deadline=$((SECONDS + 8))
    while (( SECONDS < deadline )); do
        processes=$(adb shell ps -A -o NAME | tr -d '\r') || return 1
        if ! grep -Eq "$daemon_names" <<<"$processes"; then
            return 0
        fi
        sleep 0.3
    done
    grep -E "$daemon_names" <<<"$processes" >&2
    return 1
}

kill_daemon teksystemd && kill_daemon fake-cmd-skt && kill_daemon tekrootd &&
    kill_daemon tekfiled && kill_daemon tekmdmstored && kill_daemon tekmdmserviced &&
    no_daemons || die "Old daemons did not exit."
# A previous run can carry a different debug signature; replace the packages cleanly.
adb uninstall "$app.test" >/dev/null 2>&1 || true
adb uninstall "$app" >/dev/null 2>&1 || true
adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/debug/app-debug.apk")" &&
    adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")" ||
    die "APK installation failed."

apk_path() { adb shell pm path "$1" | tr -d '\r' | sed -n '1s/^package://p'; }
apk=$(apk_path "$app")
test_apk=$(apk_path "$app.test")
uid=$(adb shell pm list packages -U "$app" | tr -d '\r' | sed -n "s/^package:app\.tekit uid:\([0-9]*\)$/\1/p")
[[ -n $apk && -n $test_apk && -n $uid ]] || die "Unable to resolve installed APKs or App UID."
adb shell pm clear "$app" >/dev/null || die "Cannot clear the App data."
adb shell "run-as $app sh -c 'rm -f cache/e2e-*-ready cache/e2e-*-resume; mkdir -p files; echo seed > files/e2e-file.txt'" ||
    die "Cannot prepare the App files."
# The permission guard's AppOps bit is granted by the OEM in production; the emulator needs it too.
adb shell "cmd appops set $app ACTIVATE_VPN allow" >/dev/null 2>&1 || true

# --- device deployment layout -------------------------------------------------------------
deploy=/data/local/tmp/tekit
adb shell "rm -rf $deploy && mkdir -p $deploy/current $deploy/staging $deploy/state $deploy/previous &&
    chmod 0777 $deploy $deploy/current $deploy/staging $deploy/state $deploy/previous" ||
    die "Cannot create $deploy."
adb push "$(host_path "$repo/android/app/build/outputs/apk/debug/app-debug.apk")" "$deploy/current/tekit.apk" >/dev/null ||
    die "Cannot push tekit.apk."
adb shell "chmod 0644 $deploy/current/tekit.apk"

abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
[[ $abi == x86_64 || $abi == arm64-v8a ]] || die "Unsupported emulator ABI $abi."
rootd="$repo/android/daemon/build/native/$abi/tekrootd"
[[ -f $rootd ]] || die "Native tekrootd was not built: $rootd"
adb push "$(host_path "$rootd")" "$deploy/current/tekrootd" >/dev/null ||
    die "Cannot push tekrootd."
adb shell "chmod 0755 $deploy/current/tekrootd"

cat >"$logs/teksystemd" <<'SCRIPT'
#!/system/bin/sh
release=${0%/*}
main=app.tekit.daemon.daemon.TekdaemonMain
[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }
exec /system/bin/app_process -Djava.class.path="$release/tekit.apk" \
    /system/bin --nice-name=teksystemd "$main" "$@"
SCRIPT
adb push "$(host_path "$logs/teksystemd")" "$deploy/current/teksystemd" >/dev/null || die "Cannot push teksystemd."
adb shell "chmod 0755 $deploy/current/teksystemd"

# --- process control ---------------------------------------------------------------------
start_fake_cmd_skt() {
    local command="nohup app_process -Djava.class.path=$test_apk /system/bin --nice-name=fake-cmd-skt app.tekit.e2e.FakeCmdSkt < /dev/null > /dev/null 2>&1 &"
    adb shell "$command"
}
start_teksystemd() {
    adb shell "su 1000 sh -c 'nohup sh $deploy/current/teksystemd daemon < /dev/null > /dev/null 2>&1 &'"
}
await_process() {
    local name=$1 deadline=$((SECONDS + 30))
    while (( SECONDS < deadline )); do
        if adb shell "pidof $name" 2>/dev/null | tr -d '\r' | grep -q .; then
            return 0
        fi
        sleep 0.2
    done
    return 1
}
start_activity() { adb shell am start -W -n "$app/.MainActivity" >>"$logs/activity.log"; }

instrument() {
    local log=$1 selectors=$2
    adb shell "am instrument -w -r -e appUid $uid -e class '$selectors' $runner" |
        tr -d '\r' >"$log"
}

passed() {
    awk -v method="$2" '
        /^INSTRUMENTATION_STATUS: test=/ { selected = ($0 == "INSTRUMENTATION_STATUS: test=" method) }
        /^INSTRUMENTATION_STATUS_CODE: (0|-)/ && selected { passed = ($0 == "INSTRUMENTATION_STATUS_CODE: 0"); exit }
        END { exit !passed }
    ' "$1"
}

test_method() {
    local class=$1 method=$2 log="$logs/$2.log"
    instrument "$log" "$tests.$class#$method" && passed "$log" "$method"
}

result() {
    local number=$1 status=$2
    shift 2
    if (( status == 0 )); then
        echo "PASS $number $*"
    else
        echo "FAIL $number $*"
        failures=$((failures + 1))
    fi
}

await_checkpoint() {
    local phase=$1 job=$2 deadline=$((SECONDS + 90)) ready next_phase
    shift 2
    while (( SECONDS < deadline )) && kill -0 "$job" 2>/dev/null; do
        ready=$(adb shell "run-as $app sh -c 'ls cache/e2e-*-ready 2>/dev/null'" | tr -d '\r')
        if grep -Fxq "cache/e2e-$phase-ready" <<<"$ready"; then
            return 0
        fi
        for next_phase in "$@"; do
            if grep -Fxq "cache/e2e-$next_phase-ready" <<<"$ready"; then
                echo "Checkpoint $phase was skipped." >&2
                return 1
            fi
        done
        sleep 0.2
    done
    echo "Checkpoint $phase did not arrive." >&2
    return 1
}

resume() { adb shell "run-as $app touch cache/e2e-$1-resume"; }

# Fake engineering-mode command service runs as root, so tekrootd is spawned as uid 0.
adb shell "setprop persist.sys.cmdservice.enable enable" >/dev/null 2>&1 || true
start_fake_cmd_skt && await_process fake-cmd-skt || die "FakeCmdSkt did not start."
start_teksystemd && await_process teksystemd || die "teksystemd did not start."
await_process tekrootd || die "teksystemd did not start tekrootd."
start_activity
sleep 1

# Both daemons leave the launcher's per-process cgroup for one named after themselves.
own_cgroup() {
    local pid
    pid=$(adb shell "pidof -s $1" | tr -d '\r') && [[ -n $pid ]] &&
        adb shell "cat /proc/$pid/cgroup" | tr -d '\r' | grep -q "^0::/.*/uid_[0-9]*/$1\$"
}
own_cgroup teksystemd && own_cgroup tekrootd
result 15 "$?" "teksystemd and tekrootd run in their own cgroups (logcat.log)"

test_method SystemdTest systemd10AppAttachesToDaemon
result 1 "$?" "App attaches to teksystemd and reads systemd.status (systemd10AppAttachesToDaemon.log)"
test_method SystemdTest systemd11StatusHasRootdRunningAsRoot
result 2 "$?" "teksystemd reports tekrootd running as uid 0 (systemd11StatusHasRootdRunningAsRoot.log)"
test_method SystemdTest systemd12PingIdentifiesTheDaemonProcess
result 3 "$?" "ping identifies teksystemd (systemd12PingIdentifiesTheDaemonProcess.log)"
test_method SystemdTest systemd17DeployStateIsAbsentOnAPlainDaemon
result 4 "$?" "a plain daemon has no deployment record (systemd17DeployStateIsAbsentOnAPlainDaemon.log)"
test_method SystemdTest systemd13RecentTasksFollowTheSystem
result 12 "$?" "systemd lists, starts and removes recent tasks (systemd13RecentTasksFollowTheSystem.log)"
test_method SystemdTest systemd18DisplayDensityTrialIsUndoneUnlessConfirmed
result 22 "$?" "a display density is undone unless confirmed (systemd18DisplayDensityTrialIsUndoneUnlessConfirmed.log)"

# Restart teksystemd while tekrootd keeps running: the new instance must reconnect with the
# persisted token and still own the root daemon.
restart_log="$logs/systemd-restart.log"
instrument "$restart_log" "$tests.SystemdTest#systemd14DetachAndReattachAfterDaemonRestart,$tests.SystemdTest#systemd15ReconnectedDaemonStillOwnsRootd" &
restart_job=$!
restart_status=0
if await_checkpoint systemd-restart "$restart_job"; then
    kill_daemon teksystemd || restart_status=1
    sleep 1
    resume systemd-restart || restart_status=1
    sleep 2
    start_teksystemd && await_process teksystemd || restart_status=1
else
    restart_status=1
fi
wait "$restart_job" || restart_status=1
passed "$restart_log" systemd14DetachAndReattachAfterDaemonRestart || restart_status=1
passed "$restart_log" systemd15ReconnectedDaemonStillOwnsRootd || restart_status=1
result 5 "$restart_status" "teksystemd restart reattaches the App and reconnects the surviving tekrootd (systemd-restart.log)"

# A redeployment types `teksystemd boot` while the runtime daemon still runs: the boot entrypoint
# must make it yield the instance lock, and the App must attach to the replacement.
takeover_status=0
old_pid=$(adb shell "pidof -s teksystemd" | tr -d '\r')
[[ -n $old_pid ]] || takeover_status=1
adb shell "su 1000 sh -c 'nohup sh $deploy/current/teksystemd boot < /dev/null > /dev/null 2>&1 &'" || takeover_status=1
takeover_deadline=$((SECONDS + 20))
new_pid=
while (( SECONDS < takeover_deadline )); do
    new_pid=$(adb shell "pidof -s teksystemd" | tr -d '\r')
    if [[ -n $new_pid && $new_pid != "$old_pid" ]] && ! adb shell "kill -0 $old_pid" 2>/dev/null; then
        break
    fi
    new_pid=
    sleep 0.3
done
[[ -n $new_pid ]] || takeover_status=1
(( takeover_status == 0 )) && test_method SystemdTest systemd10AppAttachesToDaemon || takeover_status=1
result 16 "$takeover_status" "teksystemd boot takes over from a running daemon (systemd10AppAttachesToDaemon.log)"

# --- device network module -----------------------------------------------------------------
vpn_log="$logs/vpn.log"
instrument "$vpn_log" "$tests.VpnTest" &
vpn_job=$!
wait "$vpn_job" || echo "VPN instrumentation command failed." >&2
passed "$vpn_log" vpn10SavesTheProductConfig &&
    passed "$vpn_log" vpn11StartsTheVpn
result 6 "$?" "VPN starts from the product config (vpn.log)"
passed "$vpn_log" vpn12MitmAnswersTheNetworkStatusCheck
result 7 "$?" "MITM answers the tekit network status check (vpn.log)"
passed "$vpn_log" vpn13ApplicationQueryIsRejected
result 8 "$?" "V7 is rejected and not recorded (vpn.log)"
passed "$vpn_log" vpn14MocksFollowTheLocalPolicySwitch
result 9 "$?" "five mocks follow the local policy switch (vpn.log)"
passed "$vpn_log" vpn15StopsTheVpn
result 10 "$?" "VPN stops and tears down the tunnel (vpn.log)"
passed "$vpn_log" vpn16LocalPassthroughFallsBackToDirectOrigin
result 11 "$?" "local passthrough falls back to the direct origin when no boot network exists (vpn.log)"

# --- proxy page ---------------------------------------------------------------------------
dashboard_log="$logs/dashboard.log"
instrument "$dashboard_log" "$tests.DashboardTest" &
dashboard_job=$!
wait "$dashboard_job" || echo "Dashboard instrumentation command failed." >&2
passed "$dashboard_log" dashboard09UriOpensTheSetupRoute &&
    passed "$dashboard_log" dashboard10StartsWithControllerOverrides
result 17 "$?" "the dashboard URL opens the setup route and mihomo keeps its controller despite the profile overrides (dashboard.log)"
passed "$dashboard_log" dashboard11GeckoViewConnects
result 18 "$?" "GeckoView loads metacubexd and connects to mihomo (dashboard.log)"
passed "$dashboard_log" dashboard12KernelReloadAppliesProfile
result 19 "$?" "kernel reload applies a new profile without restarting the VPN (dashboard.log)"
passed "$dashboard_log" dashboard13InvalidReloadKeepsTheRunningKernel
result 20 "$?" "an invalid profile fails the reload but keeps the old kernel running (dashboard.log)"
passed "$dashboard_log" dashboard14StopsTheVpn
result 21 "$?" "the metacubexd page tears down its VPN cleanly (dashboard.log)"

# --- self update primitives ---------------------------------------------------------------
update_log="$logs/update-package.log"
instrument "$update_log" "$tests.UpdatePackageTest#zstdStreamDecodesInTheAppProcess"
result 13 "$?" "the App unpacks a zstd stream in-process (update-package.log)"

# --- redeployment from incoming/ -----------------------------------------------------------
# A redeployment boots the pushed release from incoming/ while the runtime daemon still runs: it
# takes the instance, exchanges incoming/ into current/ and hands over to the release now in
# current/, which removes the switched-out one before it deploys. The emulator has no boot
# network, so the deployment itself stops at the network check afterwards.
incoming_status=0
incoming_manifest='{"versionCode":999999,"versionName":"e2e-incoming","apkMd5":"e2e","signature":"e2e"}'
printf '%s' "$incoming_manifest" >"$logs/incoming-version.json"
printf '{"version":4,"deployId":"e2e-incoming","deploy":{"appConfig":{},"release":%s},"status":{"phase":"starting","detail":null,"updatedAt":0}}' \
    "$incoming_manifest" >"$logs/incoming-deploy.json"
adb shell "rm -rf $deploy/incoming && mkdir $deploy/incoming && chmod 0777 $deploy/incoming &&
    cp $deploy/current/tekit.apk $deploy/current/tekrootd $deploy/current/teksystemd $deploy/incoming/" &&
    adb push "$(host_path "$logs/incoming-version.json")" "$deploy/incoming/version.json" >/dev/null &&
    adb push "$(host_path "$logs/incoming-deploy.json")" "$deploy/state/deploy.json" >/dev/null &&
    adb shell "chmod 0666 $deploy/state/deploy.json" &&
    adb shell "su 1000 sh -c 'nohup sh $deploy/incoming/teksystemd boot < /dev/null > /dev/null 2>&1 &'" ||
    incoming_status=1
incoming_deadline=$((SECONDS + 90))
switched=
while (( incoming_status == 0 && SECONDS < incoming_deadline )); do
    if adb shell "[ ! -e $deploy/incoming ]" &&
        adb shell "cat $deploy/current/version.json" | grep -q e2e-incoming; then
        switched=1
        break
    fi
    sleep 0.5
done
[[ -n $switched ]] || incoming_status=1
adb shell "cat $deploy/state/deploy.json" | tee "$logs/incoming-record.json" | grep -q '"deployId":"e2e-incoming"' ||
    incoming_status=1
result 23 "$incoming_status" "a pushed release boots from incoming/, switches itself into current/ and hands over (incoming-record.json, logcat.log)"

kill_daemon teksystemd && kill_daemon fake-cmd-skt && kill_daemon tekrootd &&
    kill_daemon tekfiled && kill_daemon tekmdmstored && kill_daemon tekmdmserviced &&
    no_daemons || echo "WARN: daemons left running." >&2

echo "$serial left running. Evidence: $logs"
(( failures == 0 ))
