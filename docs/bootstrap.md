# tekit bootstrap and boot host

First install of tekit without root: the host installer pushes the signed App APK and, when
configured, the opaque installer `appConfig`, runs the shell-side `tekit-adb` helper, and the helper
writes tekit's self MDM row through the vendor engineering mode before installing the App. The
helper starts the App with the `appConfig` intent extra; the App applies it only on a fresh install.
Starting `tekit-daemon` is the App's job, not the bootstrap's.

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and shows the output in a `Command result:` area.
The helper therefore writes a real shell script to `/sdcard/tekit/row.sh` and submits only
`/system/bin/sh /sdcard/tekit/row.sh`; the script records its own result in
`/sdcard/tekit/row.status`. The APK and the appConfig stay in `/data/local/tmp`.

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
  `cert/iflytek.pem` in the package (also embedded in the release APK for the device rewriter).

## Host paths

| Path | Role |
| --- | --- |
| [`boot/installer/index.js`](../boot/installer/index.js) | Installer entry (`--config`, `--help`) |
| [`boot/installer/pipeline.js`](../boot/installer/pipeline.js) | Phases, helper invocation, CLI failure report |
| [`boot/installer/config.js`](../boot/installer/config.js) | Config envelope, APK default, timeouts |
| [`boot/config.example/installer.json`](../boot/config.example/installer.json) | Installer config example |
| [`boot/rewriter/index.js`](../boot/rewriter/index.js) | Rewriter entry (`--config`, `--help`) |
| [`boot/config.example/rewriter.json`](../boot/config.example/rewriter.json) | Rewriter config example |
| [`tools/release/package.js`](../tools/release/package.js) | Builds the composite `tar.zst` package |

Both tools read their config from JSON; `--config <path>` selects another file and `--help` prints
usage. The installer's APK path, serial, timeouts and appConfig live in its config; the rewriter's
ports, certificate, mock toggles and upstream switch live in its config. The installer default is
`boot/config/installer.json`; the rewriter default is `boot/config/rewriter.json`.

## Host installer

From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
node boot/installer/index.js --config C:\path\to\installer.json
```

The installer config has four fields:

| Field | Meaning |
| --- | --- |
| `apk` | Optional APK path, absolute or relative to the config file, the project root or the working directory. Default: the nearest ancestor of the installer that contains `update/tekit.apk` (the package root); when no ancestor does, `<project>/update/tekit.apk`. The source tree has no such file by default, so set `apk` there. |
| `serial` | Optional adb serial, required when several devices are online. |
| `appConfig` | Optional opaque JSON value passed to the App unchanged. The installer never decodes it. |
| `timeouts` | Optional object overriding `deviceSec` (30), `unlockSec` (120), `pushSec` (120), `bootstrapSec` (180) and `daemonSec` (120). Unknown keys and non-positive values are rejected. |

The loader reads those four fields; other top-level members are ignored. The run has these phases in
a fixed order:

| Phase | What it checks | Pass condition |
| --- | --- | --- |
| `device` | Reads the APK size and SHA-256, resolves adb from `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk` or `PATH`, waits for exactly one online device or the configured serial, reads model/build/SDK/ABI | APK is a readable file; one device selected |
| `unlock` | Polls `adb shell dumpsys user` and `dumpsys window policy`; checked again before the bootstrap | `RUNNING_UNLOCKED` and no lock screen (`mIsShowing`) within `unlockSec` |
| `push` | Pushes the APK to `/data/local/tmp/tekit-install.apk`; with `appConfig`, also the config text to `/data/local/tmp/tekit-installer-app-config.json` | Pushes exit 0 |
| `bootstrap` | Runs the helper with a timeout; it drives the page and waits for `/sdcard/tekit/row.status` | Helper exits 0 within `bootstrapSec` |
| `install` | `pm path app.tekit`, then `dumpsys package app.tekit` | Package path and version are readable |
| `daemon` | `pidof tekit-daemon`, then `dumpsys activity processes` | A pid appears within `daemonSec` |
| `done` | Records completion | All previous phases passed |

A failed run marks the running phase `failed` and the remaining phases `skipped`. The pushed APK
and appConfig are removed from the device even when the bootstrap fails. Exit 0 requires every phase
to pass; the failure path exits 1 after printing the failure report to stderr.

### appConfig and first install

The installer treats `appConfig` as opaque. It keeps the exact source text of the top-level member
when the scan succeeds, otherwise the JSON re-serialization, writes it to a temporary file and
pushes that file. The helper receives its path through `--app-config`; it reads the raw bytes,
Base64-encodes them without line wrapping and starts the App with:

```text
am start -W -n app.tekit/.MainActivity --es app.tekit.installer.APP_CONFIG <base64>
```

A missing, unreadable or larger-than-64 KiB appConfig file fails the bootstrap before the
engineering mode is opened. The installer itself never parses the payload, so a new App field does
not require an installer change.

[`MainActivity`](../app/src/main/kotlin/app/tekit/MainActivity.kt) reads
`Endpoints.EXTRA_INSTALLER_APP_CONFIG` and calls
[`ProductRuntime.applyInstallerConfig`](../app/src/main/kotlin/app/tekit/ProductRuntime.kt). The App
is the only validator:

- the Base64 text and the JSON are decoded strictly as
  [`AppConfig`](../app/src/main/kotlin/app/tekit/state/AppState.kt); unknown fields are rejected;
- the decoded config applies only when `app-state.json` did not exist when the process started, and
  at most once per process;
- an existing `app-state.json` is user state and is never overwritten;
- a payload that does not decode is logged and ignored, so the install still succeeds;
- absent `AppConfig` fields keep their defaults, so the payload replaces the whole `config` object.

### Failure report

The installer keeps no run record: on failure it prints one report to stderr with the failed phase,
the primary error, the bootstrap helper output and a bounded logcat tail. The helper block carries
the command, exit status, stdout and stderr. The logcat read is `logcat -d -v threadtime -t 4000`,
filtered to
`tekit-adb|tekit-daemon|app.tekit|AndroidRuntime|ActivityManager|PackageManager` and capped at the
last 100 matching lines. A failed read prints `installer: logcat unavailable: <reason>` and never
replaces the primary error.

No diagnostics directory or file is written, and nothing is pulled from the device; the row files
stay under `/sdcard/tekit` and the next bootstrap run deletes them. A successful run prints the
serial, the installed version and the daemon pid; it has no report path.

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
9. Start `app.tekit/.MainActivity` with the Base64 appConfig extra when one was passed; a failure is
   logged and does not undo the install.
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
- **App installed but `tekit-daemon` missing:** open the App once so the accessibility activation
  starts the daemon; check the `tekit-daemon` logcat lines.
- **Invalid appConfig payload:** the App logs the decode error and keeps its default config; the
  install is not undone. A missing, unreadable or oversized file fails the bootstrap instead, before
  the row is written.
- **OEM removes the App after a successful bootstrap:** verify the row's `versionCode`,
  `appSignature` and `md5` match the pushed APK and check whether `mdmstore` took the row. This is a
  release blocker, not something to hide with retries.
- **Several devices online:** the installer refuses without `serial`; it does not guess.
- **Locked device:** the helper and the activation drive the screen, so the user must be unlocked and
  the lock screen dismissed; the run fails at `unlock`, or at `bootstrap` when the device locks again.
- **Helper timeout:** the 180 s default usually means the engineering-mode UI is stuck; the CLI
  report carries the helper output and the `tekit-adb` lines from the logcat tail.

## Rewriter

The rewriter is a separate host process that answers the OEM MDM cloud routes. It is described in
detail in [`boot/README.md`](../boot/README.md#rewriter) and
[`boot/rewriter/README.md`](../boot/rewriter/README.md). From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/rewriter.json boot/config/rewriter.json
node boot/rewriter/index.js
```

The config has `listen.httpPort` (default 80), `listen.httpsPort` (default 443),
`listen.privatePort` (default 44752; `null` disables each listener), `cert` (combined PEM, required
when HTTPS or the private listener is enabled), `mocks` (per-route booleans, default true) and
`upstream` (default true). In the source tree the example uses
`../../develop/release/cert/iflytek.pem`; the packaging step rewrites it to `../../cert/iflytek.pem`
in the package, which points at the package's `cert/iflytek.pem` from `boot/config/`. The APK embeds
the same PEM for the device rewriter. Port `0` binds an ephemeral port. Unknown fields and wrong
types are rejected.

The routes are the boot-time MDM answers: empty success JSON for `sendMessageV3`, `checkCodeV3`,
`insertViolationRecord` and `uploadViolationV4`; 403 for `queryApplicationByConditionV7`; the
`loginWayV3` response rewrite that forces `data.isMessageLogin=1`; the five embedded strategy/site
bodies for `teaManage`, `userStrategy`, `devStrategy`, `wobSite` and `appSite`; and the
`dcp-upload/upload` and `admin/v3/log/upload` success bodies. Matching is
case-insensitive host plus exact path, the first match wins, and a disabled toggle falls through.
Unmatched requests go upstream with hop-by-hop headers stripped; origin errors and a 30 s timeout
answer 502. The private listener answers
`GET /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` with
`{"network":"tekit","role":"boot","version":1}`; the App pins the rewriter certificate and reads it
to prove that it reaches the boot network. It also answers
`POST /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough`: the App sends the signed V7 request in a
frame, the boot host forwards it to `api.changyan.com` over verified HTTPS and returns the origin
response, so the public `queryApplication` 403 route is not used. There is no WebSocket passthrough.

The five mock bodies are compiled into `rewriter/mock.data.js` from `mock/*.json`; run
`node boot/scripts/build-mocks.js` after changing `mock/`. The release tool runs it automatically
before packaging.

## Composite package

`node tools/release/package.js` builds one composite archive under `develop/release/out/`:

```text
tekit-2.5.0-105.tar.zst
SHA256SUMS
volumes/
```

The name follows `tekit-<versionName>-<versionCode>.tar.zst`. The archive root is `tekit/` with:

```text
tekit/
  boot/                 installer/, rewriter/, scripts/, package.json, config.example/
  cert/iflytek.pem      combined PEM (private key and chain) for both rewriters
  update/tekit.apk      signed release APK (embeds the same PEM for the device rewriter)
  README.txt
  SHA256SUMS
```

There is exactly one `config.example`, at `boot/config.example/`. `SHA256SUMS` next to the archive
hashes the archive; the inner `SHA256SUMS` lists `update/tekit.apk`, `cert/iflytek.pem` and every
file under `boot/`. `volumes/` carries the archive split into at most 90 MiB parts with its own
`SHA256SUMS`, for Gitee. A failed install prints the failure report to stderr and writes no files.
`--skip-build` packages an existing release APK without running Gradle. On a host with
Node.js 20+, adb and a device:

```powershell
tar -xf develop\release\out\tekit-2.5.0-105.tar.zst
Set-Location tekit
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
# edit boot/config/installer.json
node boot/installer/index.js

Copy-Item boot/config.example/rewriter.json boot/config/rewriter.json
# the packaged example already points at ../../cert/iflytek.pem
node boot/rewriter/index.js
```

The package's own `README.txt` records the APK and signing-certificate SHA-256 values and describes
the installer's CLI failure report.

## Gate 0 unverified

The page behavior is observed: it splits arguments on whitespace, does not expand variables, treats
`;` literally, shows output in a `Command result:` area, and may keep `start_btn1` on `END` after a
run. The automator clicks an `END` button once to finish the running command, then enters the short
text and clicks the button again; the page is only a launcher, never a result source. The rest of
these assumptions have not been checked end to end on a real device.
Results belong in uncommitted notes outside the release package.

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
| `content` exists in the engineering-mode shell, and the page runs `/system/bin/sh /sdcard/tekit/row.sh` as uid 1000 | Row script channel |
| `/sdcard/tekit` is writable by the helper and readable by the engineering-mode shell | Row script channel |
| The shell-owned PackageInstaller session with installer `com.android.packageinstaller` installs silently when the whitelist lists tekit | Bootstrap install |
| `am start -W ... --es app.tekit.installer.APP_CONFIG <base64>` delivers a 64 KiB Base64 extra to `MainActivity` | First-install appConfig |
| `app-state.json` absence at process start reliably identifies a fresh install | When the appConfig applies |
| `logcat -b all -v threadtime`, `dmesg`, `UsageStats` foreground events, recents and `getInitialDisplayDensity` behave as used | Logs, dock, display density |
| `getTaskSnapshot` plus the framework `GraphicBuffer` to `Bitmap` conversion produce task thumbnails on the target ROM | Dock thumbnails; `/data/system_ce` is not read |
