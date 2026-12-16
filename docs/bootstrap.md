# tekit bootstrap and boot host

First install of tekit without root: the host installer pushes the signed App APK and, when
configured, the opaque installer `appConfig`, runs the shell-side `tekit-adb` helper, and the helper
writes tekit's self MDM row through the vendor engineering mode before installing the App. The
helper starts `app.tekit/.SettingsActivity` with the `appConfig` intent extra; only a `PRIMARY`
process reads and applies that extra. Bootstrap operates on the main user (user 0): the self row,
install whitelist, shell settings and App install target that user. Starting `tekit-daemon` is not
part of the bootstrap. In the current role model the main-user App process is the `COMPANION`, which
has no UI; the managed-profile bootstrap that installs the App into a managed profile and starts a
`PRIMARY` is not implemented, and no current bootstrap path starts the daemon.

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and shows the output in a `Command result:` area.
The helper therefore writes a real shell script to `/sdcard/tekit/row.sh` and submits only
`/system/bin/sh /sdcard/tekit/row.sh`; the script records its own result in
`/sdcard/tekit/row.status`. The APK and the appConfig are staged in `/data/local/tmp`: the helper
deletes the APK after the install, and the installer removes both after the bootstrap, also when it
fails.

The host side is pure JavaScript ([`boot/README.md`](../boot/README.md)); the device side is the
`adb` Gradle module ([`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)).

## Prerequisites

- A device visible to `adb devices`, USB debugging allowed, lock screen dismissed.
- `com.sprd.engineermode` and `com.iflytek.mdmservice` present.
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
in [`boot/README.md`](../boot/README.md#installer). What the phases rely on:

- `unlock` requires `RUNNING_UNLOCKED` and a dismissed lock screen, and is checked again right
  before `bootstrap`, because the helper drives the screen.
- `push` places the APK at `/data/local/tmp/tekit-install.apk` and, with `appConfig`, its exact JSON
  text at `/data/local/tmp/tekit-installer-app-config.json`; both are removed after the bootstrap,
  also when it fails.
- `bootstrap` runs the device helper below; `install` and `daemon` only observe the result, with
  `pm path`/`dumpsys package` and `pidof tekit-daemon`. The bootstrap does not start the daemon, so
  the `daemon` phase fails when none is running.
- A failed run prints the failed phase, the primary error, the helper output and a filtered logcat
  tail to stderr, exits 1 and writes no file; nothing is pulled from the device.

The `appConfig` value is opaque to the installer and the helper; the App is its only validator. The
contract is in [contracts.md](contracts.md#installer-appconfig).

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
3. `am start -W -n com.sprd.engineermode/.EngineerModeActivity` (10 s timeout).
4. Create `/sdcard/tekit`, delete `row.status`, `row.started`, `row.log` and `row-check.log` from
   an earlier run, and write `/sdcard/tekit/row.sh`. The script runs the command built by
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
5. Merge `app.tekit` into `Settings.Global.install_whitelist` (`;a;b;` form; existing entries kept)
   through the settings provider, using the `com.android.shell` calling package/attribution.
6. Install the pushed APK with a shell-owned PackageInstaller session: create with installer
   `com.android.packageinstaller`, `openWrite("base.apk")`, copy, `fsync`, commit, and receive the
   result through a local `IIntentSender`. No `pm install`
   ([`ShellInstaller`](../adb/src/main/kotlin/app/tekit/adb/ShellInstaller.kt)).
   Then grant `READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE` to `app.tekit` through
   `IPackageManager.grantRuntimePermission`; a refusal aborts the bootstrap.
7. Set `android:activate_vpn` to `MODE_ALLOWED` with the hidden `AppOpsManager.setMode` reflection
   API from the `com.android.shell` package context; a refusal is reported and is not retried
   through the `appops` CLI
   ([`ShellAppOps`](../adb/src/main/kotlin/app/tekit/adb/ShellAppOps.kt)).
8. Merge `app.tekit/app.tekit.EngineerModeActivationService` into
   `Settings.Secure.enabled_accessibility_services` and set `accessibility_enabled=1`, preserving
   other services ([`ShellSettings`](../adb/src/main/kotlin/app/tekit/adb/ShellSettings.kt)).
9. Start `app.tekit/.SettingsActivity` with the Base64 appConfig extra when one was passed; a failure is
   logged and does not undo the install. In the main user the App process resolves as `COMPANION`,
   so `SettingsActivity` finishes without applying the extra and no UI opens.
10. Verify `app.tekit` with `PackageManager.getPackageInfo`, delete the pushed APK when it is under
    `/data/local/tmp`, and exit 0.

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

The helper never opens the OEM provider, never runs `content` through `ProcessBuilder`, never uses
`su`/root, never starts the daemon and keeps no deployment state. Only the engineering-mode `Adb
shell` runs `row.sh` as uid 1000; the remaining CLI call is `am start`.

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
- **Row succeeds but the install session fails or returns `STATUS_PENDING_USER_ACTION`:** "row
  present, package missing" is the safe intermediate. Check `install_whitelist` and the session
  installer, then rerun; the row command updates the existing row.
- **Helper exits 0 but `app.tekit` is absent:** the `install` phase fails. The error carries the
  `pm path` output; read the PackageManager/ActivityManager lines in the logcat tail.
- **App installed but `tekit-daemon` missing:** the bootstrap does not start the daemon and the
  installer's `daemon` phase fails. In the main user the App is the Companion role with no UI; the
  manual start command on the Status page requires a Primary process, which the managed bootstrap
  would provide and which is not implemented. Check the `tekit-daemon` logcat lines if a daemon was
  started manually.
- **Invalid appConfig payload:** a `PRIMARY` `SettingsActivity` logs the decode error and keeps its
  default config; the install is not undone. In the main-user path the process is the Companion and
  the extra is not applied. A missing, unreadable or oversized file fails the bootstrap instead,
  before the row is written.
- **OEM removes the App after a successful bootstrap:** verify the row's `versionCode`,
  `appSignature` and `md5` match the pushed APK and check whether `mdmstore` took the row. This is a
  release blocker, not something to hide with retries.
- **Several devices online:** the installer refuses without `serial`; it does not guess.
- **Locked device:** the helper drives the screen, so the user must be unlocked and the lock screen
  dismissed; the run fails at `unlock`, or at `bootstrap` when the device locks again.
- **Helper timeout:** the 180 s default usually means the engineering-mode UI is stuck; the CLI
  report carries the helper output and the `tekit-adb` lines from the logcat tail.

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
