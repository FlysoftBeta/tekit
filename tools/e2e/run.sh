#!/usr/bin/env bash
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
case $(uname -s) in
MINGW*|MSYS*|CYGWIN*)
    windows=1
    export MSYS_NO_PATHCONV=1
    sdk=$(cygpath -u "$sdk")
    suffix=.exe
    manager_suffix=.bat
    gradle=./gradlew.bat
    export JAVA_HOME='C:/Program Files/Android/Android Studio/jbr'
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
    local name deadline
    name=$(adb emu avd name 2>/dev/null | tr -d '\r' | sed -n '1p')
    if [[ -z $name ]]; then
        if ! "$emulator" -list-avds | tr -d '\r' | grep -Fxq "$avd"; then
            printf 'no\n' | "$avdmanager" create avd --name "$avd" --package "$image" || return 1
        fi
        nohup "$emulator" -avd "$avd" -no-window -no-audio -no-boot-anim \
            -gpu swiftshader_indirect -no-snapshot -port "${serial#emulator-}" \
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
trap 'adb logcat -d -v threadtime -s tekit-eng tekit-adb tekit-cmdsrv tekit-cmdsrv_priv tekit-vpn tekit-mihomo MitmServer EngConnection AndroidRuntime >"$logs/logcat.log" 2>&1' EXIT
if [[ $# == 0 ]]; then
    (cd "$repo/android" && "$gradle" :app:assembleDebug :app:assembleDebugAndroidTest) \
        >"$logs/build.log" 2>&1 || die "Gradle failed. See $logs/build.log."
fi

kill_daemon() {
    local pids
    pids=$(adb shell "pidof $1 || true" | tr -d '\r') || return 1
    [[ -z $pids ]] || adb shell "kill -9 $pids"
}

no_daemons() {
    local processes deadline=$((SECONDS + 6))
    while (( SECONDS < deadline )); do
        processes=$(adb shell ps -A -o NAME | tr -d '\r') || return 1
        if ! grep -Eq "$1" <<<"$processes"; then
            return 0
        fi
        sleep 0.2
    done
    grep -E "$1" <<<"$processes" >&2
    return 1
}

kill_daemon tekit-eng && kill_daemon tekit-adb && kill_daemon tekit-cmd-skt &&
    kill_daemon tekit-cmdsrv && no_daemons '^tekit-(eng$|adb$|cmd-skt$|cmdsrv$|priv[:])' ||
    die "Old daemons did not exit."
adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/debug/app-debug.apk")" &&
    adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")" ||
    die "APK installation failed."
apk_path() { adb shell pm path "$1" | tr -d '\r' | sed -n '1s/^package://p'; }
apk=$(apk_path "$app")
test_apk=$(apk_path "$app.test")
uid=$(adb shell pm list packages -U "$app" | tr -d '\r' | sed -n "s/^package:app\.tekit uid:\([0-9]*\)$/\1/p")
[[ -n $apk && -n $test_apk && -n $uid ]] || die "Unable to resolve installed APKs or App UID."
adb shell pm clear "$app" >/dev/null || die "Cannot clear the App data."
adb shell "run-as $app sh -c 'rm -f cache/e2e-*-ready cache/e2e-*-resume cache/e2e-apk-*; mkdir -p files; echo seed > files/e2e-file.txt'" ||
    die "Cannot prepare the App files."

start_daemon() {
    local name=$1 role=$2 identity=$3 command
    command="nohup app_process -Djava.class.path=$apk /system/bin --nice-name=tekit-$name app.tekit.daemon.$role < /dev/null > /dev/null 2>&1 &"
    if [[ $identity == shell ]]; then
        adb shell "su 2000 sh -c '$command'"
    else
        adb shell "$command"
    fi
}

start_fake_cmd_skt() {
    local command
    command="nohup app_process -Djava.class.path=$test_apk /system/bin --nice-name=tekit-cmd-skt app.tekit.e2e.FakeCmdSkt < /dev/null > /dev/null 2>&1 &"
    adb shell "$command"
}

start_activity() { adb shell am start -W -n "$app/.MainActivity" >>"$logs/activity.log"; }

dump_app_screen() {
    adb shell 'uiautomator dump /data/local/tmp/tekit-e2e-ui.xml >/dev/null && cat /data/local/tmp/tekit-e2e-ui.xml' >"$1"
}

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
    local phase=$1 job=$2 deadline=$((SECONDS + 50)) ready next_phase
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

shell_client() {
    adb shell "su 2000 timeout -k 1s 10s app_process -Djava.class.path=$test_apk /system/bin app.tekit.e2e.ShellHttpClient '$1'"
}

route_output() { shell_client "$1" 2>"$2.err" | tr -d '\r' >"$2"; }

expect_route() {
    local url=$1 status=$2 body=$3 log=$4
    route_output "$url" "$log" && [[ $(sed -n '1p' "$log") == "status=$status" ]] || return 1
    [[ -z $body || $(sed '1d' "$log") == "$body" ]]
}

start_fake_cmd_skt && sleep 1
start_daemon adb adb.AdbMain shell && sleep 1
start_daemon eng eng.EngMain root && start_activity &&
    test_method EngTest eng10EngAttached
result 1 "$?" "eng attaches to the App (eng10EngAttached.log)"

test_method EngTest eng11AdbOnline
result 2 "$?" "adb daemon ONLINE as uid 2000 (eng11AdbOnline.log)"

test_method EngTest eng12ResolveUid
result 3 "$?" "eng.resolveUid agrees with package manager (uid $uid)"

test_method EngTest eng13PackageFileAndIdentity
file_status=$?
owner=$(adb shell "stat -c '%u' /data/data/$app/files/e2e-file.txt" 2>"$logs/stat.log" | tr -d '\r')
[[ $owner == "$uid" ]]
owner_status=$?
result 4 "$((file_status || owner_status))" "cmdsrv started through cmd_skt; package file owner ${owner:-unknown} (eng13PackageFileAndIdentity.log)"

test_method EngTest eng14PingAllNodes
result 5 "$?" "ping results for eng, adb, cmdsrv and priv (eng14PingAllNodes.log)"

test_method EngTest eng15ClosePriv && no_daemons '^tekit-priv:'
priv_status=$?
test_method EngTest eng16StopCmdSrv && no_daemons '^tekit-cmdsrv$'
result 6 "$((priv_status || $?))" "close/stop removed topology nodes and processes (eng15ClosePriv.log, eng16StopCmdSrv.log)"

kill_daemon tekit-adb && test_method EngTest eng17AdbOffline
offline_status=$?
start_daemon adb adb.AdbMain shell && sleep 1 && test_method EngTest eng11AdbOnline
result 7 "$((offline_status || $?))" "adb OFFLINE then ONLINE; UID resolution survives adb loss (eng17AdbOffline.log)"

crash_log="$logs/eng-crash.log"
instrument "$crash_log" "$tests.EngTest#eng18EngCrashDisconnects,$tests.EngTest#eng19EngRestartReattaches" &
crash_job=$!
crash_status=0
reattach_status=0
old_app_pid=
if await_checkpoint kill-eng "$crash_job"; then
    old_app_pid=$(adb shell pidof "$app" | tr -d '\r')
    start_activity || crash_status=1
    kill_daemon tekit-eng && no_daemons '^tekit-(cmdsrv$|priv:)' || crash_status=1
    resume kill-eng || crash_status=1
else
    crash_status=1
fi
if await_checkpoint eng-disconnected "$crash_job" restart-eng; then
    dump_app_screen "$logs/eng-disconnected.xml" &&
        grep -Fq 'text="eng 未连接"' "$logs/eng-disconnected.xml" || crash_status=1
    resume eng-disconnected || crash_status=1
else
    crash_status=1
fi
if await_checkpoint restart-eng "$crash_job"; then
    [[ -n $old_app_pid && $(adb shell pidof "$app" | tr -d '\r') == "$old_app_pid" ]] || reattach_status=1
    start_daemon eng eng.EngMain root && resume restart-eng || reattach_status=1
else
    reattach_status=1
fi
wait "$crash_job" || crash_status=1
passed "$crash_log" eng18EngCrashDisconnects && passed "$crash_log" eng19EngRestartReattaches || crash_status=1
result 8 "$((crash_status || reattach_status))" "SIGKILL cleanup and reattach in App pid ${old_app_pid:-unknown} (eng-crash.log)"

vpn_log="$logs/vpn.log"
instrument "$vpn_log" "$tests.VpnTest" &
vpn_job=$!
apk_routes_status=1
mock_status=0
reject_status=0
reload_status=1
stop_status=1
tun=
if await_checkpoint vpn-routes "$vpn_job" vpn-reload vpn-stopped; then
    md5=$(adb shell "run-as $app cat cache/e2e-apk-md5" | tr -d '\r') || md5=
    [[ -n $md5 ]]
    apk_routes_status=$?
    expect_route "http://example.com/tekit/apk/$md5.apk" 200 'tekit e2e apk' "$logs/apk-route" || apk_routes_status=1
    expect_route "http://api.changyan.com/mdm/sendMessageV3" 200 '{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}' \
        "$logs/mdm-mock" || mock_status=1
    expect_route "http://api.changyan.com/mdm/dev/queryApplicationByConditionV7" 403 'Forbidden' \
        "$logs/mdm-reject" || reject_status=1
    adb shell ip -o address show >"$logs/ip-running.log"
    tun=$(awk '$4 == "172.19.0.1/30" { print $2; exit }' "$logs/ip-running.log")
    resume vpn-routes || apk_routes_status=1
fi
result 9 "$apk_routes_status" "APK served from the local cache through the VPN MITM (apk-route)"
result 10 "$((mock_status || reject_status))" "MDM mock and reject routes (mdm-mock, mdm-reject)"

if await_checkpoint vpn-reload "$vpn_job" vpn-stopped; then
    expect_route "http://example.com/tekit/apk/$md5.apk" 200 'tekit e2e apk' "$logs/apk-route-reload" &&
        expect_route "http://api.changyan.com/mdm/sendMessageV3" 200 "" "$logs/mdm-reload" &&
        expect_route "http://api.changyan.com/mdm/dev/queryApplicationByConditionV7" 403 "" "$logs/mdm-reload-reject"
    reload_status=$?
    resume vpn-reload || reload_status=1
fi
result 11 "$reload_status" "routes stay live after a profile reload (reload-*)"

if await_checkpoint vpn-stopped "$vpn_job"; then
    if adb shell ip -o link show >"$logs/ip-stopped.log" && [[ -n $tun ]] &&
        ! awk -v tun="$tun:" '$2 == tun { found=1 } END { exit !found }' "$logs/ip-stopped.log"; then
        stop_status=0
    fi
    resume vpn-stopped || stop_status=1
fi
wait "$vpn_job" || echo "VPN instrumentation command failed." >&2

passed "$vpn_log" vpn09aConfiguresTheProduct && passed "$vpn_log" vpn10aSetsAlwaysOn &&
    passed "$vpn_log" vpn10bReadsAlwaysOn && passed "$vpn_log" vpn10cRunsWithoutConsent
result 12 "$?" "config, always-on set/read and consent-free start (vpn.log)"
passed "$vpn_log" vpn11ShellRoutes && passed "$vpn_log" vpn12Controller
result 13 "$?" "ShellHttpClient routes, /version and bundled yacd (vpn.log)"
passed "$vpn_log" vpn13ProfileReload
result 14 "$?" "invalid profile unchanged and live rule reload (vpn.log)"
passed "$vpn_log" vpn14aDisablesAlwaysOn && passed "$vpn_log" vpn14bStopsVpn && (( stop_status == 0 ))
result 15 "$?" "always-on off and TUN teardown (ip-stopped.log)"

kill_daemon tekit-eng && kill_daemon tekit-adb && kill_daemon tekit-cmd-skt &&
    no_daemons '^tekit-(eng$|adb$|cmd-skt$|cmdsrv$|priv[:])' || echo "WARN: daemons left running." >&2

echo "$serial left running. Evidence: $logs"
(( failures == 0 ))
