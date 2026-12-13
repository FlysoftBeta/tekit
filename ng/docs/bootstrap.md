# ng bootstrap and boot host

First install of tekit without root: one adb session pushes the App APK, runs the shell-side
`tekit-adb` helper, and the helper writes tekit's self MDM row through the vendor engineering mode
before installing the App. Starting `tekit-daemon` is the App's job, not the bootstrap's.

## Prerequisites

- A device visible to `adb devices`, USB debugging allowed, user unlocked.
- `com.sprd.engineermode` and `com.iflytek.mdmservice` present.
- A built App APK. The pushed file is the App APK itself; it contains `app.tekit.adb.BootstrapMain`.
- `adb` in `PATH`, and `bash` for `install.sh` (on Windows use Git Bash, not the WSL `bash`).
- `JAVA_HOME` pointing at the Android Studio JDK only when building the APK.

## Host paths

| Path | Role |
| --- | --- |
| [`bootstrap/install.sh`](../bootstrap/install.sh) | Minimal host script: push APK, run the helper, propagate its exit status |
| [`tools/boot/install.js`](../tools/boot/install.js) | Phased boot installer with success gating and diagnostics |
| [`bootstrap/README.md`](../bootstrap/README.md) | The helper's step-by-step description and its failure states |

`install.sh` takes an optional APK path and defaults to
`ng/app/build/outputs/apk/debug/app-debug.apk`. It pushes to
`/data/local/tmp/tekit-bootstrap.apk` and runs:

```bash
adb shell CLASSPATH=/data/local/tmp/tekit-bootstrap.apk app_process /system/bin \
    --nice-name=tekit-adb app.tekit.adb.BootstrapMain /data/local/tmp/tekit-bootstrap.apk
```

Its `EXIT` trap always removes the pushed APK. Exit `0` means the helper finished; it does not wait
for the App to activate `tekit-daemon`.

`tools/boot/install.js` adds phases, a daemon wait and a diagnostics scene:

```powershell
# from ng/
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/boot/install.js
node tools/boot/install.js --apk ..\develop\release\out\ng\tekit.apk --serial <serial>
node tools/boot/install.js --out ..\develop\tmp\ng\boot-run --timeout 180
```

| Option | Meaning |
| --- | --- |
| `--apk <path>` | APK to install; default `../develop/release/out/ng/tekit.apk` when present, otherwise `app/build/outputs/apk/debug/app-debug.apk` |
| `--serial <serial>` | Target one device; required when several are online |
| `--out <dir>` | Diagnostics directory; default `../develop/tmp/ng/boot-<timestamp>` |
| `--timeout <sec>` | Wait for an unlocked user and for `tekit-daemon`; default `120` |
| `--help`, `-h` | Print usage and exit |

## Helper flow

[`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) runs as uid 2000 and
performs these steps in order:

1. Resolve the APK path from the first argument, else `java.class.path`; it must exist.
2. Build the shell `systemMain` context and read the archive metadata with the shell
   `PackageManager`: package name, `versionCode`, `versionName` (falling back to `versionCode`),
   signer DER MD5, APK file MD5 and size
   ([`ApkMetadata`](../adb/src/main/kotlin/app/tekit/adb/ApkMetadata.kt)). A package other than
   `app.tekit` aborts before any row is written.
3. `am start -W -n com.sprd.engineermode/.EngineerModeActivity` (10 s timeout).
4. Connect `UiAutomation`, drive `DEBUG&LOG -> Adb shell`, and enter one command as uid 1000. The
   command is built by
   [`SelfRowCommand`](../adb/src/main/kotlin/app/tekit/adb/SelfRowCommand.kt): a `content query`
   on `content://com.iflytek.mdmservice.provider.AppInfoProvider/policy`, then `content update
   ... --where "PACKAGE_NAME='app.tekit'"` or `content insert ... --bind ...`. Values are
   `appId=1922656`, `name=tekit`, `packageName=app.tekit`,
   `downloadUrl=https://api.changyan.com/tekit/apk/<md5>.apk`, `type=0`, `size`, `versionCode`,
   `versionName`, `appSignature`, `md5`, `rating=5.0`. Home is pressed and `UiAutomation` is
   disconnected on every path. `Error`, `Exception`, `SecurityException` or `Permission Denial` in
   the page output aborts before anything is installed.
5. Merge `app.tekit` into `Settings.Global.install_whitelist` (`;a;b;` form; existing entries kept)
   through the settings provider.
6. Install the pushed APK with a shell-owned PackageInstaller session: create with installer
   `com.android.packageinstaller`, `openWrite("base.apk")`, copy, `fsync`, commit, and receive the
   result through a local `IIntentSender`. No `pm install`
   ([`ShellInstaller`](../adb/src/main/kotlin/app/tekit/adb/ShellInstaller.kt)).
7. Set `android:activate_vpn` to `MODE_ALLOWED` with the hidden `AppOpsManager.setMode` reflection
   API; a refusal is reported and is not retried through the `appops` CLI
   ([`ShellAppOps`](../adb/src/main/kotlin/app/tekit/adb/ShellAppOps.kt)).
8. Merge `app.tekit/app.tekit.EngineerModeActivationService` into
   `Settings.Secure.enabled_accessibility_services` and set `accessibility_enabled=1`, preserving
   other services ([`ShellSettings`](../adb/src/main/kotlin/app/tekit/adb/ShellSettings.kt)).
9. `am start -W -n app.tekit/.MainActivity`; a failure is logged and does not undo the install.
10. Verify `app.tekit` with `PackageManager.getPackageInfo`, delete the pushed APK when it is under
    `/data/local/tmp`, and exit 0.

The helper never opens the OEM provider, never runs `content` through `ProcessBuilder`, never uses
`su`/root, never starts the daemon and keeps no state. Only the engineering-mode `Adb shell` runs
the row command as uid 1000; the remaining CLI call is `am start`.

## Boot host phases

`tools/boot/install.js` runs the phases in this fixed order:

| Phase | What it checks | Pass condition |
| --- | --- | --- |
| `device` | Resolves `adb` (env, `ng/local.properties`, `%LOCALAPPDATA%\Android\Sdk`), hashes the APK, selects exactly one online device or `--serial`, reads model/build/SDK | Device online, APK readable |
| `unlock` | Polls `adb shell dumpsys user` until it contains `RUNNING_UNLOCKED` | Unlocked within `--timeout` |
| `push` | `adb push <apk> /data/local/tmp/tekit-bootstrap.apk` | Push exit 0 |
| `bootstrap` | Runs `tekit-adb` with a 180 s timeout | Helper exit 0 |
| `install` | `pm path app.tekit`, then `dumpsys package app.tekit` | Package path exists, `versionCode`/`versionName` readable |
| `daemon` | `pidof tekit-daemon`, then a `ps -A` line match | A pid found within `--timeout` |
| `done` | Records completion | All previous phases passed |

The run succeeds only when every phase reaches `passed`. On success it writes `summary.json` under
the scene directory and prints the version and daemon pid. On failure the remaining phases are
recorded as `skipped`, and the tool exits 1 after writing the diagnostics scene.

## Diagnostics

The scene directory always contains `summary.json`: every phase with `name`, `startedAt`,
`finishedAt`, `status` and `detail`, plus the serial, APK, APK SHA-256, installed version and daemon
pid. A failed run adds:

| File | Content |
| --- | --- |
| `device.txt` | `adb devices -l` and `ro.build.version.release`, `ro.build.version.sdk`, `ro.product.model`, `ro.product.cpu.abi` |
| `package.txt` | `pm path app.tekit` and the last 400 lines of `dumpsys package app.tekit` |
| `settings.txt` | `enabled_accessibility_services`, `install_whitelist`, `appops get app.tekit ACTIVATE_VPN` |
| `processes.txt` | `ps -A` lines matching `tekit`, `app.tekit` or `sprd.engineermode` |
| `logcat.txt` | Last 500 lines of `logcat -d -v threadtime` filtered to `tekit-adb`, `tekit-daemon`, `AndroidRuntime`, `ActivityManager`, `PackageManager` |
| `bootstrap.log` | The helper command, exit status, stdout and stderr; a note when the phase never ran |
| `README.txt` | Failed phase, its message, the next step for that phase and the file list |

The failure message on stderr names the phase and the scene directory.

## Failure modes

- **Row step fails or the engineering mode never reaches `Adb shell`:** nothing is installed. The
  device state is unchanged; fix the UI/permissions and rerun. The row is what keeps mdmservice from
  removing the App.
- **Row succeeds but the install session fails or returns `STATUS_PENDING_USER_ACTION`:** "row
  present, package missing" is the safe intermediate. Check `install_whitelist` and the session
  installer, then rerun; the row command updates the existing row.
- **Helper exits 0 but `app.tekit` is absent:** `install` phase fails. Read `package.txt`, the
  whitelist in `settings.txt` and the PackageManager/ActivityManager lines.
- **App installed but `tekit-daemon` missing:** open the App once so the accessibility activation
  starts the daemon; check `enabled_accessibility_services` and the `tekit-daemon` logcat lines.
- **OEM removes the App after a successful bootstrap:** verify the row's `versionCode`,
  `appSignature` and `md5` match the pushed APK and check whether `mdmstore` took the row. This is a
  release blocker, not something to hide with retries.
- **Several devices online:** the tool refuses without `--serial`; it does not guess.
- **Locked user:** the helper and the activation need an unlocked user; the run fails at `unlock`.
- **Helper timeout:** the 180 s bound usually means the engineering-mode UI is stuck; `bootstrap.log`
  and `logcat.txt` carry the `tekit-adb` lines.

## Gate 0 unverified

The code is written to these assumptions but none of them has been checked on a real device. Results
belong in the uncommitted `develop/tmp/` notes.

| Assumption | Where it matters |
| --- | --- |
| `content insert/update` to `AppInfoProvider` works as uid 1000 from the engineering-mode `Adb shell`, including a null calling package | Self row, bootstrap, daemon self registration |
| The provider rejects a direct shell (uid 2000) write | Why the helper uses the engineering mode instead |
| A package whose row was written first survives mdmservice (`PACKAGE_ADDED` check) | Safe intermediate and self-protection |
| `mdmstore` picks up the `APP_INFO` row / whitelist sync | Release blocker for every installed package |
| The real `APP_INFO` columns and types match the query/update names | Catalogue reads and writes |
| uid 1000 can call the `IPackageManager` and `IPackageInstaller` binders passed over the bridge | Every package query, install and uninstall |
| Shell-written accessibility settings bind the service, and the accessibility automation can reach the vendor pages | App activation and its `boot` command |
| `cgroupDetach` removes the daemon from the launcher's `pid_<pid>` group | Daemon surviving the engineering-mode task |
| `content` exists in the engineering-mode shell and the page's output carries errors | Bootstrap row step |
| The shell-owned PackageInstaller session with installer `com.android.packageinstaller` installs silently when the whitelist lists tekit | Bootstrap install |
| `logcat -b all -v threadtime`, `dmesg`, `UsageStats` foreground events, recents and `getInitialDisplayDensity` behave as used | Logs, dock, display density |
| `/data/system_ce/0/snapshots/<id>_reduced.jpg` is readable by uid 1000 | Dock thumbnails; icons are the fallback |
