#!/usr/bin/env bash
set -uo pipefail

repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
avd=tekit36
serial=emulator-${TEKIT_EMULATOR_PORT:-5556}
app=app.tekit
runner=$app.test/androidx.test.runner.AndroidJUnitRunner
tests=$app.e2e
image='system-images;android-36;google_apis;x86_64'
direct=http://connectivitycheck.gstatic.com/generate_204
demo=/data/data/$app/files/tekit-demo.txt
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

kill_daemon tekit-eng && kill_daemon tekit-adb &&
    no_daemons '^tekit-(eng$|adb$|cmdsrv$|priv[:])' || die "Old daemons did not exit."
adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/debug/app-debug.apk")" &&
    adb install -r -t "$(host_path "$repo/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")" ||
    die "APK installation failed."
apk_path() { adb shell pm path "$1" | tr -d '\r' | sed -n '1s/^package://p'; }
apk=$(apk_path "$app")
test_apk=$(apk_path "$app.test")
uid=$(adb shell pm list packages -U "$app" | tr -d '\r' | sed -n "s/^package:app\.tekit uid:\([0-9]*\)$/\1/p")
[[ -n $apk && -n $test_apk && -n $uid ]] || die "Unable to resolve installed APKs or App UID."
adb shell "run-as $app sh -c 'rm -f cache/e2e-*-ready cache/e2e-*-resume'" || die "Cannot clear old checkpoints."

start_daemon() {
    local name=$1 role=$2 identity=$3 command
    command="nohup app_process -Djava.class.path=$apk /system/bin --nice-name=tekit-$name app.tekit.daemon.$role < /dev/null > /dev/null 2>&1 &"
    if [[ $identity == shell ]]; then
        adb shell "su 2000 sh -c '$command'"
    else
        adb shell "$command"
    fi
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

root_tests=RootDaemonTest
adb_tests=AdbModeTest
vpn_tests=VpnTest

start_activity && start_daemon eng eng.EngMain root &&
    test_method "$root_tests" rootAttachedWithoutAdb
root_status=$?
start_daemon adb adb.AdbMain shell && test_method "$root_tests" adbOnline
adb_status=$?
result 1 "$((root_status || adb_status))" "ROOT eng, adb discovered, cmdsrv OFFLINE (rootAttachedWithoutAdb.log, adbOnline.log)"

test_method "$root_tests" resolveAppUid
result 2 "$?" "eng.resolveUid agrees with package manager (uid $uid)"

test_method "$root_tests" packageFileAndIdentity
file_status=$?
owner=$(adb shell "stat -c '%u' '$demo'" 2>"$logs/stat.log" | tr -d '\r')
[[ $owner == "$uid" ]]
owner_status=$?
result 3 "$((file_status || owner_status))" "package file owner ${owner:-unknown}, read/write and priv identity (packageFileAndIdentity.log)"

test_method "$root_tests" pingAllNodes
result 4 "$?" "ping results for eng, adb, cmdsrv and priv (pingAllNodes.log)"

test_method "$root_tests" closePriv && no_daemons '^tekit-priv:'
priv_status=$?
test_method "$root_tests" stopCmdSrv && no_daemons '^tekit-cmdsrv$'
result 5 "$((priv_status || $?))" "close/stop removed topology nodes and processes (closePriv.log, stopCmdSrv.log)"

kill_daemon tekit-adb && test_method "$root_tests" adbOffline
offline_status=$?
start_daemon adb adb.AdbMain shell && test_method "$root_tests" adbOnline
result 6 "$((offline_status || $?))" "adb OFFLINE/UNAVAILABLE then ONLINE (adbOffline.log, adbOnline.log)"

crash_log="$logs/eng-crash.log"
instrument "$crash_log" "$tests.$root_tests#engCrashDisconnects,$tests.$root_tests#engRestartReattaches" &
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
passed "$crash_log" engCrashDisconnects && passed "$crash_log" engRestartReattaches || crash_status=1
result 7 "$((crash_status || reattach_status))" "SIGKILL cleanup and reattach in App pid ${old_app_pid:-unknown} (eng-crash.log)"

root_screen() {
    local log=$1
    dump_app_screen "$log" &&
        grep -Fq 'text="ROOT"' "$log" && grep -Fq 'text="eng"' "$log"
}

wait_root_screen() {
    local log=$1 deadline=$((SECONDS + 12))
    while (( SECONDS < deadline )); do
        root_screen "$log" && return 0
    done
    return 1
}

force_stop_check() {
    local eng_pid app_pid
    eng_pid=$(adb shell pidof tekit-eng | tr -d '\r') && [[ -n $eng_pid ]] || return 1
    start_activity && wait_root_screen "$logs/uid-observer-before.xml" || return 1
    app_pid=$(adb shell pidof "$app" | tr -d '\r') && [[ -n $app_pid ]] || return 1
    adb shell am force-stop "$app" && start_activity && wait_root_screen "$logs/uid-observer-after.xml" || return 1
    [[ -n $(adb shell pidof "$app") &&
       $(adb shell pidof "$app" | tr -d '\r') != "$app_pid" &&
       $(adb shell pidof tekit-eng | tr -d '\r') == "$eng_pid" ]]
}

force_stop_check
result 8 "$?" "activity showed ROOT after force-stop with same eng (uid-observer-after.xml)"

kill_daemon tekit-eng && no_daemons '^tekit-eng$' &&
    start_daemon eng eng.EngMain shell && test_method "$adb_tests" shellModeDisablesWrites
result 9 "$?" "shell eng ADB, cmdsrv UNAVAILABLE, write and always-on UNSUPPORTED_MODE (shellModeDisablesWrites.log)"

shell_client() {
    adb shell "su 2000 timeout -k 1s 10s app_process -Djava.class.path=$test_apk /system/bin app.tekit.e2e.ShellHttpClient '$1'"
}

route_output() { shell_client "$1" 2>"$2.err" | tr -d '\r' >"$2"; }

expect_route() {
    local url=$1 status=$2 body=$3 log=$4
    route_output "$url" "$log" && [[ $(sed -n '1p' "$log") == "status=$status" ]] || return 1
    [[ -z $body || $(sed '1d' "$log") == "$body" ]]
}

local_routes() {
    local prefix=$1 status=0
    expect_route http://example.com/ok 200 '{"code":200}' "$logs/$prefix-http" || status=1
    expect_route https://example.com/ok 200 '{"code":200}' "$logs/$prefix-https" || status=1
    expect_route https://reject.example.com/reject 403 '' "$logs/$prefix-reject" || status=1
    expect_route https://example.com/echo 200 '' "$logs/$prefix-echo" &&
        [[ $(sed -n '2p' "$logs/$prefix-echo") == 'GET /echo' ]] &&
        grep -Fixqi 'X-Tekit-E2E: shell' "$logs/$prefix-echo" || status=1
    return "$status"
}

kill_daemon tekit-eng && no_daemons '^tekit-eng$' && start_daemon eng eng.EngMain root ||
    echo "Could not restart ROOT eng." >&2
adb shell cmd appops set "$app" ACTIVATE_VPN default || die "Cannot reset the test app's VPN consent."
expect_route "$direct" 204 '' "$logs/direct-without-vpn"
baseline=$?
vpn_log="$logs/vpn.log"
instrument "$vpn_log" "$tests.$vpn_tests" &
vpn_job=$!
appops_status=1
routes_status=1
reload_status=1
stop_status=1
direct_evidence=
tun=
if await_checkpoint vpn-routes "$vpn_job" vpn-reload vpn-stopped; then
    adb shell cmd appops get "$app" ACTIVATE_VPN >"$logs/appops.log" &&
        grep -q 'ACTIVATE_VPN: allow' "$logs/appops.log"
    appops_status=$?
    adb shell ip -o address show >"$logs/ip-running.log"
    tun=$(awk '$4 == "172.19.0.1/30" { print $2; exit }' "$logs/ip-running.log")
    local_routes routes
    routes_status=$?
    if expect_route "$direct" 204 '' "$logs/direct-with-vpn"; then
        direct_evidence="DIRECT 204"
    elif (( baseline != 0 )) && grep -Eq 'UnknownHostException|SocketTimeoutException|ConnectException|NoRouteToHostException|SocketException' "$logs/direct-without-vpn.err"; then
        direct_evidence="DIRECT unavailable before VPN (direct-without-vpn.err)"
    else
        direct_evidence="DIRECT failed (direct-with-vpn)"
        routes_status=1
    fi
    resume vpn-routes || routes_status=1
fi
if await_checkpoint vpn-reload "$vpn_job" vpn-stopped; then
    local_routes reload
    reload_status=$?
    resume vpn-reload || reload_status=1
fi
if await_checkpoint vpn-stopped "$vpn_job"; then
    if adb shell ip -o link show >"$logs/ip-stopped.log" && [[ -n $tun ]] &&
        ! awk -v tun="$tun:" '$2 == tun { found=1 } END { exit !found }' "$logs/ip-stopped.log"; then
        stop_status=0
    fi
    resume vpn-stopped || stop_status=1
fi
wait "$vpn_job" || echo "VPN instrumentation command failed." >&2

passed "$vpn_log" vpn10aSetsAlwaysOn && passed "$vpn_log" vpn10bReadsAlwaysOn &&
    passed "$vpn_log" vpn10cRunsWithoutConsent && (( appops_status == 0 ))
result 10 "$?" "always-on set/read by root eng, consent-free start (vpn.log, appops.log)"
passed "$vpn_log" vpn11ShellRoutes && (( routes_status == 0 ))
result 11 "$?" "uid 2000 HTTP/TLS mocks, reject and echo; ${direct_evidence:-routes unavailable}"
passed "$vpn_log" vpn12Controller
result 12 "$?" "authenticated /version and bundled yacd /ui/ (vpn.log)"
passed "$vpn_log" vpn13ProfileReload && (( reload_status == 0 ))
result 13 "$?" "invalid profile unchanged, live rule reload and routes (vpn.log, reload-*)"
passed "$vpn_log" vpn14aDisablesAlwaysOn && passed "$vpn_log" vpn14bStopsVpn && (( stop_status == 0 ))
result 14 "$?" "always-on off and TUN teardown (vpn.log, ip-stopped.log)"

echo "$serial left running. Evidence: $logs"
(( failures == 0 ))
