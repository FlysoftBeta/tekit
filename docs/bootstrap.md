# tekit bootstrap and boot host

First install of tekit without root is driven by the host installer. It pushes the signed App APK
and, when configured, the opaque installer `appConfig`, runs the shell-side `tekit-adb` helper, and
the helper prepares both App users: the main user's Companion and the managed profile's Primary.
The helper writes tekit's self MDM row through the vendor engineering mode, ensures the global
install whitelist, runs a uid 1000 profile helper from the installed APK to create or adopt the
managed profile, installs the App into both users, grants the managed App its VPN AppOp, starts the
managed Primary with the `appConfig` extra, starts a daemon whose target is the managed profile, and
configures the main Companion. The main-user Companion has no UI; the managed Primary is the only
App process with UI.

The first install is host-driven. The App has no in-app first-run bootstrap or onboarding flow, and
no App data is imported from a main-user installation.

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and shows the output in a `Command result:` area.
The helper therefore writes real shell scripts under `/sdcard/tekit` and submits only
`/system/bin/sh /sdcard/tekit/<script>.sh`; the scripts record their own results. The installed APK
runs the profile helper and the daemon as uid 1000 processes: the profile helper is launched by
`profile.sh`, and the daemon command is submitted on the page without a script and is not staged
under `/sdcard`. The APK and the appConfig are staged in `/data/local/tmp`: the helper deletes the
APK after a successful run, and the installer removes both after the bootstrap, also when it fails.

The host side is pure JavaScript ([`boot/README.md`](../boot/README.md)); the device side is the
`adb` Gradle module ([`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)) and
the uid 1000 helper
[`ProfileSetupMain`](../daemon/src/main/kotlin/app/tekit/daemon/ProfileSetupMain.kt).

## Prerequisites

- A device visible to `adb devices`, USB debugging allowed, lock screen dismissed.
- `com.sprd.engineermode` and `com.iflytek.mdmservice` present.
- A device where the main user can hold a managed profile. A managed profile that the bootstrap
  helper is to adopt must match the marker rules below; an existing unmarked managed profile is a
  conflict.
- Node.js 20 or newer and `adb` in `PATH` on the host. The installer needs no Java toolchain;
  `JAVA_HOME` is only for building the APK and for `node tools/release/package.js`.
- An App APK. In the composite package it is `update/tekit.apk`; from the source tree set `"apk"` in
  the installer config, for example `app/build/outputs/apk/debug/app-debug.apk`.
- For the rewriter's HTTPS and private TLS listeners, the combined PEM shipped at
  `cert/iflytek.pem` in the package; the APK embeds the same PEM for the device rewriter.

## Host installer

The installer ([`boot/installer`](../boot/installer/index.js)) reads `boot/config/installer.json`
(or `--config <path>`) with the fields `apk`, `serial`, `appConfig` and `timeouts`, then runs the
phases `device`, `unlock`, `push`, `bootstrap`, `install`, `daemon` and `done` in that order. From
the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
```

The config fields, the APK default, the timeouts, the phase table and the CLI failure report are
in [`boot/README.md`](../boot/README.md#installer). The default `bootstrapSec` is 300. What the phases
rely on:

- `unlock` requires `RUNNING_UNLOCKED` and a dismissed lock screen, and is checked again right
  before `bootstrap`, because the helper drives the screen three times: the self-row script, the
  profile helper script and the managed daemon command.
- `push` places the APK at `/data/local/tmp/tekit-install.apk` and, with `appConfig`, its exact JSON
  text at `/data/local/tmp/tekit-installer-app-config.json`; both are removed after the bootstrap,
  also when it fails.
- `bootstrap` runs the device helper below. The helper installs the App into the main user and the
  managed profile, starts the managed Primary and starts `tekit-daemon` for the managed profile.
- `install` checks the main-user App with `pm path` and `dumpsys package`, reads the managed profile
  marker with `settings get global tekit_managed_profile_user` (a positive integer; missing or
  invalid fails the phase), then checks `pm list packages --user <id> app.tekit` for the same App
  in the managed profile.
- `daemon` polls `pidof tekit-daemon` (falling back to `dumpsys activity processes`) until a daemon
  is visible. The bootstrap starts the daemon through the engineering-mode direct command with
  target=managed and waits for exactly that process name; the App and the accessibility service are
  not the daemon start path.
- A failed run prints the failed phase, the primary error, the helper output and a filtered logcat
  tail to stderr, exits 1 and writes no file; nothing is pulled from the device.

The `appConfig` value is opaque to the installer and the helper; the App is its only validator. The
contract is in [contracts.md](contracts.md#installer-appconfig). The helper passes it to the managed
Primary; the main-user Companion is not started.

## Device helper

[`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) runs as uid 2000 and takes
`<apk> [--app-config <path>]`; the APK falls back to `java.class.path`. It performs these steps in
order:

1. Parse the arguments, read the appConfig file when given (it must exist, be readable and be at
   most 64 KiB), and resolve the APK path; the APK must exist.
2. Build the system context for the APK `PackageManager`, and a `com.android.shell` package
   context for settings/AppOps attribution. The shell uid (2000) owns `com.android.shell`; the
   framework package `android` belongs to uid 1000 and is rejected by the settings provider. Read
   the archive metadata with the shell `PackageManager`: package name, `versionCode`, `versionName`
   (falling back to `versionCode`), signer DER MD5, APK file MD5 and size
   ([`ApkMetadata`](../adb/src/main/kotlin/app/tekit/adb/ApkMetadata.kt)). A package other than
   `app.tekit` aborts before any row is written.
3. Create `/sdcard/tekit`, delete the row, profile and system-package outputs of an earlier run and
   write `/sdcard/tekit/row.sh`. The script runs the command built by
   [`SelfRowCommand`](../adb/src/main/kotlin/app/tekit/adb/SelfRowCommand.kt): a `content query`
   on `content://com.iflytek.mdmservice.provider.AppInfoProvider/policy`, then
   `content update ... --where "PACKAGE_NAME='app.tekit'"` or `content insert ... --bind ...`.
   Values are `appId=1922656`, `name=tekit`, `packageName=app.tekit`,
   `downloadUrl=https://api.changyan.com/tekit/apk/<md5>.apk`, `type=0`, `size`, `versionCode`,
   `versionName`, `appSignature`, `md5`, `rating=5.0`. Then connect `UiAutomation`, drive
   `DEBUG&LOG -> Adb shell`, and submit exactly `/system/bin/sh /sdcard/tekit/row.sh` through
   [`EngineerModeAutomator`](../activation/src/main/kotlin/app/tekit/activation/EngineerModeAutomator.kt):
   click an `END` button once to end a running command, enter the text, click `start_btn1` once and
   press Home. The engineering-mode page is only a launcher; no result is read from it. Poll
   `/sdcard/tekit/row.started` and `/sdcard/tekit/row.status` for up to 60 s. A present status must
   read `rc=0` and `present=yes`; a missing `row.started` means the page never ran the script. A
   timeout or a failed status is reported with the tail of `row.log`. `UiAutomation` is disconnected
   on every path.
4. Merge `app.tekit` into `Settings.Global.install_whitelist` (`;a;b;` form; existing entries kept)
   through the settings provider, using the `com.android.shell` calling package/attribution.
5. Install the pushed APK into the main user with a shell-owned PackageInstaller session: create
   with installer `com.android.packageinstaller`, target user 0, `openWrite("base.apk")`, copy,
   `fsync`, commit, and receive the result through a local `IIntentSender`. No `pm install`
   ([`ShellInstaller`](../adb/src/main/kotlin/app/tekit/adb/ShellInstaller.kt)). The global
   whitelist is the only installer setting consulted; no MDM row or OEM refresh is sent for this
   install. Read the main user's installed source directory with the shell `PackageManager`.
6. Enumerate the main user's installed packages with the system `PackageManager`, keep every
   package with `FLAG_SYSTEM` (updated system apps keep this flag too), and write the sorted,
   deduplicated names to `/sdcard/tekit/system-packages.txt`. An empty list aborts the bootstrap.
7. Write `/sdcard/tekit/profile.sh` and open the engineering-mode page again. The page submits
   `/system/bin/sh /sdcard/tekit/profile.sh`; the script starts the uid 1000 profile helper from the
   installed main-user App APK and waits for its result. The bootstrap requires `profile.status`
   `rc=0 timeout=no` and a `profile.result` line `userId=<id>` for a child user id. See
   [Profile script and marker](#profile-script-and-marker).
8. Install the same pushed APK into the managed user with another shell-owned PackageInstaller
   session, this time with target user `<id>`. The global whitelist still lists `app.tekit`; there is
   no MDM row write or OEM refresh. Read the managed App's source directory with the hidden
   `IPackageManager.getPackageInfo(app.tekit, 0, <id>)`, not from the main-user install, grant both
   storage permissions to the managed App, and grant its `app.tekit` UID the `android:activate_vpn`
   AppOp before the managed Primary starts.
9. Start the managed Primary with `am start -W -n app.tekit/.SettingsActivity --user <id>` and the
   `app.tekit.installer.APP_CONFIG` extra when an appConfig was passed. The main Companion is not
   started. A refused `am start` fails the bootstrap. The shell AppOp grant does not supply
   `VpnService.prepare` consent; the managed App checks its prepare consent intent.
10. Submit the managed daemon command on the engineering-mode page again. The command is generated
    by [`DaemonLaunch.command`](../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt)
    from the managed source directory and the managed user id, and is not staged under `/sdcard`.
    Wait up to 60 s for `pidof tekit-daemon`.
11. Configure the main Companion: grant its storage permissions, set `android:activate_vpn` to
    `MODE_ALLOWED` with the hidden `AppOpsManager.setMode` reflection API from the
    `com.android.shell` package context, and merge
    `app.tekit/app.tekit.EngineerModeActivationService` into
    `Settings.Secure.enabled_accessibility_services` with `accessibility_enabled=1`, preserving
    other services. The managed user receives storage grants and its own
    `android:activate_vpn` AppOp but no accessibility entry. The bootstrap grants AppOps only; it
    does not grant `VpnService.prepare` consent, and the managed App checks its prepare consent
    intent.
12. Verify `app.tekit` in the main and managed users with `PackageManager`, delete the pushed APK
    when it is under `/data/local/tmp`, and exit 0. The appConfig file is left for the installer's
    cleanup.

The start order is: install the App into both users, grant the managed App its storage permissions
and `android:activate_vpn` AppOp, start the managed Primary, start the managed-target daemon, then
configure the main Companion's storage, AppOp and accessibility service. The managed Primary starts
only after its AppOp grant; the managed daemon starts only after the managed Primary.

The appConfig file is read as raw bytes, Base64-encoded without line wrapping and passed to the
managed Primary's `SettingsActivity` in `app.tekit.installer.APP_CONFIG`. The helper does not decode
it. `SettingsActivity` is the only validator: it applies the decoded config only when
`app-state.json` did not exist when the process started, at most once per process; an existing record
is never overwritten, and a payload that does not decode is logged and ignored. The contract is in
[contracts.md](contracts.md#installer-appconfig).

### Row script

The page is not a shell, so the `if`/`then`/`else` row command lives in a file. `SelfRowCommand.full`
is that command and `SelfRowCommand.query` is the check query; the surrounding protocol is fixed:

```sh
#!/system/bin/sh
exec >/sdcard/tekit/row.log 2>&1
echo started > /sdcard/tekit/row.started
<SelfRowCommand.full(row)>
rc=$?
<SelfRowCommand.query()> > /sdcard/tekit/row-check.log 2>&1
if grep -q app.tekit /sdcard/tekit/row-check.log; then present=yes; else present=no; fi
echo "rc=$rc present=$present" > /sdcard/tekit/row.status
```

`row.started` appears as soon as the script runs, `row-check.log` holds the query result, and
`row.status` is written last even when the row command failed. The script and its logs stay under
`/sdcard/tekit` on the device; the next bootstrap run deletes the stale files.

### Profile script and marker

After the main-user App is installed, `/sdcard/tekit/profile.sh` starts the uid 1000 profile helper
from the installed main-user App APK:

```text
/system/bin/env CLASSPATH=<mainSourceDir> /system/bin/app_process /system/bin app.tekit.daemon.ProfileSetupMain --packages /sdcard/tekit/system-packages.txt --result /sdcard/tekit/profile.result
```

The page runs `/system/bin/sh /sdcard/tekit/profile.sh` as uid 1000; the script launches this
one-line command from the installed main-user App APK. The source directory and the file paths cannot
contain whitespace. `ProfileSetupMain` accepts exactly one `--packages <file>` and one
`--result <path>` argument, in either order, and runs only when its uid is 1000. It reads the
packages file as one package name per line, ignoring blank lines and surrounding whitespace;
`ProfileSetupPackages` treats every entry as a system package and builds the profile's disallowed
package list with the retained set described in [architecture.md](architecture.md#managed-profile).

`profile.sh` writes `profile.log` and `profile.started`, removes an earlier `profile.result` and
`profile.status`, starts the helper in the background, and waits at most 120 s. It writes the status
last:

```sh
#!/system/bin/sh
exec >/sdcard/tekit/profile.log 2>&1
echo started > /sdcard/tekit/profile.started
rm -f /sdcard/tekit/profile.result /sdcard/tekit/profile.status
<profileSetupCommand> &
pid=$!
# poll $pid for up to 120 s
```

- When the helper finishes, the script writes `rc=<exit code> timeout=no`; a helper exit code of 0
  without a non-empty result file is reported as `rc=1`.
- A helper that does not exit within 120 s is killed, and the script writes `rc=124 timeout=yes`.
- The helper writes `profile.result` itself: `userId=<id>` on success, `error=<reason>` on failure
  when the result path is known. The reason is a single line.

The helper reads and writes the device-global `Settings.Global.tekit_managed_profile_user` marker
through the settings provider; the value is the profile user id. It reads the main user's profile
group from the system `UserManager`:

- **No marker:** when the main user has no managed child, the helper creates a managed profile
  named `tekit` with parent user 0, `FLAG_MANAGED_PROFILE` and the disallowed package list, then
  writes the marker immediately. When a managed child already exists without a marker, the result
  is the `existing_without_marker` conflict; the helper does not adopt it.
- **Marker present:** the marker must parse to a child user id in 1..99999 and name the sole
  managed child of the main user. A non-numeric or out-of-range marker is `marker_invalid`; no
  managed child is `profile_missing`; more than one is `multiple`; a different managed child is
  `profile_mismatch`; a disabled profile is `disabled`; a quiet profile is `quiet`.
- **Adopt:** a valid marker that names the sole managed child, with that profile enabled and not
  quiet, is adopted.
- **Ready:** the helper starts the selected profile in the background when it is not running and
  waits up to 60 s for the profile to be running, unlocked and initialized. It never sets or
  queries a profile owner, never enables or un-quiets an existing profile, and never replaces an
  existing marker. A failure leaves the profile and marker in place.

`ProfileSetupMain` is launched from the installed main-user App APK and `profile.sh` is run by the
page, both as uid 1000; neither is an App process, uses the App session or bridge, or opens the OEM
provider.

### Managed install and managed daemon

The managed install is the same APK and the same shell session code as the main install, with
target user `<id>` and installer package `com.android.packageinstaller`. The global whitelist is
already merged; no `APP_INFO` row and no mdmservice refresh are written for the managed install.
The managed App's source directory is read from that user's package view. The managed App receives
both storage permissions and its `android:activate_vpn` AppOp before the managed Primary starts.
The accessibility service remains configured only for the main Companion, which also keeps its own
`android:activate_vpn` AppOp. The shell grants the AppOp only: the managed App checks the
`VpnService.prepare` consent intent.

The managed daemon command is one line generated by `DaemonLaunch.command(managedSourceDir, id)`:

```text
/system/bin/env CLASSPATH=<managedSourceDir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <id>
```

The page runs it directly as uid 1000; it is not written under `/sdcard`. The helper submits it on a
fresh engineering-mode page and polls `pidof tekit-daemon` for up to 60 s. The same command builder
is used by the Primary's manual activation entry and the Companion's automatic activation. The daemon
then attaches to the managed profile's `app.tekit` Primary.

`tekit-adb` never opens the OEM provider itself, never runs `content` through `ProcessBuilder` and
never uses `su`/root. `content` runs only in `row.sh` as uid 1000; the helper's own CLI calls are
`am start` and `pidof`.

## Failure modes

- **Row step fails or the engineering mode never reaches `Adb shell`:** nothing is installed. The
  helper output in the CLI report carries the automation failure; `row.status`, `row.log` and
  `row-check.log` stay under `/sdcard/tekit` on the device. Fix the state the message names and
  rerun.
- **`row.started` never appears:** the page did not run `/system/bin/sh /sdcard/tekit/row.sh`; the
  helper output in the CLI report contains the automation failure. Check that `/sdcard/tekit/row.sh`
  exists and that the `Adb shell` page accepted the command.
- **`row.status` reports `rc=1` or `present=no`:** the row command or its check failed; the helper
  reports the status with the tail of `row.log`, and the full `row.log` and `row-check.log` stay
  under `/sdcard/tekit`.
- **Main install session fails or reports `STATUS_PENDING_USER_ACTION`:** "row present, package
  missing" is the safe intermediate. Check `install_whitelist` and the session installer, then
  rerun; the row command updates the existing row.
- **Profile helper fails or writes `error=<reason>`:** the main Companion is installed, but the
  managed profile is not ready and no managed App or daemon is started. `profile.status`,
  `profile.log`, `profile.started` and `profile.result` stay under `/sdcard/tekit`. A marker
  conflict names one of `existing_without_marker`, `marker_invalid`, `profile_missing`,
  `profile_mismatch`, `multiple`, `disabled` or `quiet`; resolve the profile/marker state and rerun.
  A timeout writes `rc=124 timeout=yes` in `profile.status`; the helper is killed and may have
  written the marker before the profile became ready.
- **`profile.result` is missing or has no valid `userId`:** when `profile.status` reports
  `rc=0 timeout=no`, the bootstrap reads `profile.result`; a missing file or a result without a
  child `userId` fails the bootstrap with the tail of `profile.log`. Check that the helper could
  write `/sdcard/tekit/profile.result` and that it reported a child user id.
- **Managed install session fails:** the main Companion and the profile remain. Check the session
  installer and target user in the error; rerun reuses the existing marker/profile and reinstalls
  into both users.
- **Managed Primary start fails:** the main Companion, profile and managed App are installed, but
  the managed `SettingsActivity` did not start. The error carries the `am start` output and target
  user; check the SettingsActivity component and the user state.
- **Daemon does not appear:** the helper reports the daemon-visible wait failure and exits non-zero,
  so the installer's `daemon` phase is not reached. If the helper exited 0 but the installer's
  `daemon` phase cannot find the process, the daemon exited or is not visible; check the
  `tekit-daemon` lines in the logcat tail, the `tekit_managed_profile_user` marker and the managed
  user. The bootstrap starts the daemon through EngineerMode with target=managed; the App and the
  accessibility service are not its start path.
- **Invalid appConfig payload:** the managed Primary `SettingsActivity` logs the decode error and
  keeps its default config; the install is not undone. A missing, unreadable or oversized file
  fails the bootstrap instead, before the row is written. The main-user Companion is not started
  and does not receive the extra.
- **OEM removes the App after a successful bootstrap:** verify the row's `versionCode`,
  `appSignature` and `md5` match the pushed APK and check whether `mdmstore` took the row. This is a
  release blocker, not something to hide with retries.
- **Several devices online:** the installer refuses without `serial`; it does not guess.
- **Locked device:** the helper drives the screen, so the user must be unlocked and the lock screen
  dismissed; the run fails at `unlock`, or at `bootstrap` when the device locks again.
- **Helper timeout:** the 300 s default `bootstrapSec` usually means the engineering-mode UI is
  stuck or one of the helper's page waits has not returned; the CLI report carries the helper
  output and the `tekit-adb` lines from the logcat tail.

## Rewriter

The host rewriter (`node boot/rewriter/index.js`) is a separate process that answers the OEM MDM
cloud routes during and after the bootstrap: the local strategy/site bodies, the empty success
answers for the verify-code and violation routes, the telemetry success bodies, the `loginWayV3`
rewrite, a 403 for `queryApplicationByConditionV7`, and the private TLS listener with the Boot
Network status and the V7 passthrough the App uses. Its config, route table and private API are in
[`boot/README.md`](../boot/README.md#rewriter); the device-side rewriter is described in
[architecture.md](architecture.md#rewriter).

## Composite package

The release package ([release.md](release.md#build-and-package)) carries `boot/`, `cert/iflytek.pem`
and `update/tekit.apk` under one `tekit/` root, so the installer finds the APK without an `apk`
field and the rewriter example already points at `../../cert/iflytek.pem`. The steps to run it
from an extracted package are in [`boot/README.md`](../boot/README.md#composite-release-package).
