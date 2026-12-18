# tekit boot host suite

Pure JavaScript host tools for tekit, run with Node.js 20 or newer. There are no third-party
dependencies and no host shell scripts: the installer and the rewriter are CommonJS programs that
run on the build machine, never on the device.

| Tool | Entry | Role |
| --- | --- | --- |
| Installer | `node boot/installer/index.js` | Pushes the App APK and the opaque `appConfig`, runs the device-side `tekit-adb` helper, verifies the managed profile marker and `app.tekit` in the managed profile, and waits for `tekit-daemon` |
| Rewriter | `node boot/rewriter/index.js` | Answers the OEM MDM cloud routes, rejects the application-list query, forwards every other request upstream, and serves the private status and passthrough API |

The composite release package carries this directory under `tekit/boot/`. The architecture,
implementation and idea docs are in the source tree's `docs/` directory; they are not staged into
the release package.

## Layout

| Path | Role |
| --- | --- |
| [`installer/index.js`](installer/index.js) | Installer entry: `--config`, `--help` |
| [`installer/pipeline.js`](installer/pipeline.js) | Phases, helper invocation, diagnostics |
| [`installer/config.js`](installer/config.js) | Config envelope, APK default, timeouts |
| [`installer/adb.js`](installer/adb.js) | adb discovery and argv wrapper |
| [`rewriter/index.js`](rewriter/index.js) | Rewriter entry: `--config`, `--help` |
| [`rewriter/routes.js`](rewriter/routes.js) | Route table and per-route toggles |
| [`rewriter/server.js`](rewriter/server.js) | HTTP, HTTPS and private TLS listeners |
| [`rewriter/private.js`](rewriter/private.js) | Private status path and the bounded passthrough handler |
| [`rewriter/upstream.js`](rewriter/upstream.js) | Unmatched requests to their origin |
| [`rewriter/cert.js`](rewriter/cert.js) | Combined PEM loader for HTTPS and the private listener |
| [`rewriter/mock.data.js`](rewriter/mock.data.js) | Generated mock bodies |
| [`scripts/build-mocks.js`](scripts/build-mocks.js) | `mock/*.json` to `rewriter/mock.data.js` |
| [`config.example/`](config.example) | Example installer and rewriter configs |
| [`rewriter/README.md`](rewriter/README.md) | Rewriter reference |

## Configuration

Both tools read JSON; the only switches are `--config <path>` and `--help`. The installer takes the
APK path, serial, timeouts and appConfig from its config; the rewriter takes the listen ports,
certificate, mock toggles and upstream switch from its config.

- Installer default: `boot/config/installer.json`, resolved from this directory. The file is not
  committed; create it from [`config.example/installer.json`](config.example/installer.json).
- Rewriter default: `boot/config/rewriter.json`, searched relative to the working directory, this
  directory and the project root. Create it from
  [`config.example/rewriter.json`](config.example/rewriter.json).
- Rewriter certificate: in the source tree the example reads the combined PEM through
  `../../develop/release/cert/iflytek.pem` (gitignored). The packaging step rewrites it to
  `../../cert/iflytek.pem`, which is the package-local `cert/iflytek.pem`.

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
Copy-Item boot/config.example/rewriter.json boot/config/rewriter.json
```

## Installer

```powershell
# from the project root
node boot/installer/index.js
node boot/installer/index.js --config C:\path\to\installer.json
```

`--help` prints the usage. The run exits 0 only when every phase passed; otherwise it exits 1 and
prints the failed phase, the error and a filtered logcat tail to stderr.

### Installer config

| Field | Meaning |
| --- | --- |
| `apk` | Optional APK path, absolute or relative to the config file, the project root or the working directory. Default: the nearest ancestor of the installer that contains `update/tekit.apk` (the package root); when no ancestor does, `<project>/update/tekit.apk`. The source tree has no such file by default, so set `apk` there. |
| `serial` | Optional adb serial. Required when more than one device is online; `null` or omitted means no serial, and a blank or non-string value is rejected. |
| `appConfig` | Optional opaque JSON value passed unchanged to the managed Primary's `SettingsActivity` by the helper. The installer never decodes it. |
| `timeouts` | Optional object overriding `deviceSec` (30), `unlockSec` (120), `pushSec` (120), `bootstrapSec` (300) and `daemonSec` (120). Unknown keys and non-positive values are rejected. The example config sets `bootstrapSec` to 300. |

The loader reads `apk`, `serial`, `timeouts` and `appConfig`; other top-level members are ignored.
Relative `apk` paths are tried against the config directory, the project root and the working
directory, and the first existing file wins.

### Installer phases

| Phase | What it does | Pass condition |
| --- | --- | --- |
| `device` | Reads the APK size and SHA-256, resolves adb (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk`, `PATH`), waits for exactly one online device or the configured serial, reads model/build/SDK/ABI | APK is a file; one device selected |
| `unlock` | Polls `adb shell dumpsys user` and `dumpsys window policy`; checked again before the bootstrap | `RUNNING_UNLOCKED` and no lock screen (`mIsShowing`) within `unlockSec` |
| `push` | Pushes the APK to `/data/local/tmp/tekit-install.apk`; with `appConfig`, also pushes its JSON text (the exact source text when available) to `/data/local/tmp/tekit-installer-app-config.json` | Both pushes exit 0 |
| `bootstrap` | Runs the pushed APK's `BootstrapMain` as uid 2000: `CLASSPATH=/data/local/tmp/tekit-install.apk app_process /system/bin --nice-name=tekit-adb app.tekit.adb.BootstrapMain /data/local/tmp/tekit-install.apk [--app-config /data/local/tmp/tekit-installer-app-config.json]` | Helper exits 0 within `bootstrapSec` |
| `install` | Reads `settings get global tekit_managed_profile_user`, then `pm list packages --user <id> app.tekit`, then `dumpsys package app.tekit` | The marker is a positive integer, the managed package is listed and the package metadata is readable |
| `daemon` | `pidof tekit-daemon`, then `dumpsys activity processes` | A daemon pid appears within `daemonSec`; the helper starts it through the engineering mode with target=managed |
| `done` | Records completion | All previous phases passed |

On failure the remaining phases are marked `skipped`. The host removes the staged APK and appConfig
from `/data/local/tmp` after the bootstrap phase, including on failure; the profile script, logs,
status and result under `/sdcard/tekit` stay for diagnosis.

### Bootstrap sequence

The device helper `app.tekit.adb.BootstrapMain` runs as uid 2000 from the pushed APK. In order it:

1. Reads the APK metadata and requires package `app.tekit`.
2. Ensures the main-user `install_whitelist` contains `app.tekit`.
3. Writes `/sdcard/tekit/profile.sh` and submits `/system/bin/sh /sdcard/tekit/profile.sh` on the
   engineering-mode page; the uid-1000 profile helper runs from the same pushed APK and creates or
   adopts the managed profile.
4. Installs the single base APK into the managed profile with a shell-owned PackageInstaller session
   and reads the installed source directory.
5. Grants the managed App both storage permissions and the `android:activate_vpn` AppOp.
6. Starts the managed Primary `app.tekit/.SettingsActivity` as the managed user with the optional
   installer appConfig.
7. Submits the daemon command for the managed user on the engineering-mode page and waits for
   `pidof tekit-daemon`.
8. Verifies the managed install and deletes the pushed APK when it is under `/data/local/tmp`.

The sequence is managed-only: it installs no main Companion, writes no main-user MDM row, configures no
main-user setting and verifies no main-user package. The main Companion is created and configured by
the App's Companion setup after the managed Primary handshake; that path is not part of this host
bootstrap. The helper sets no profile owner and performs no rollback: a failure leaves completed
steps in place and a rerun reuses them.

### Engineering-mode page

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and reports output in a `Command result:` area. The
helper opens the page, enters one command and presses `start_btn1`; an `END` button is pressed once
to finish a running command. The automator leaves the page after submitting, presses Home and treats
the submission as complete; completion is read from the script's status file and, for the daemon,
from `pidof`, never from the page. The two submitted commands are
`/system/bin/sh /sdcard/tekit/profile.sh` and the direct daemon command. Commands stay one line with
no shell quoting, so the pushed APK path and the installed source directory must not contain
whitespace.

### Profile helper

The helper writes `/sdcard/tekit/profile.sh` and submits `/system/bin/sh /sdcard/tekit/profile.sh`
on the engineering-mode page. The script runs the uid-1000 profile helper from the same pushed APK:

```text
/system/bin/env CLASSPATH=<pushed APK> /system/bin/app_process /system/bin app.tekit.daemon.ProfileSetupMain --result /sdcard/tekit/profile.result
```

The helper takes `--result <path>` and reads the main user's installed package facts itself; it
applies the App's packaged package policy to a new profile. The APK path must be one whitespace-free
token. The script writes `profile.started` when it runs, starts the helper in the background and
waits at most 120 s before writing `profile.status`; the helper writes `profile.result`. The
bootstrap requires status `rc=0 timeout=no` and result `userId=<child id>`.

| File | Content |
| --- | --- |
| `profile.sh` | The profile setup script submitted on the page |
| `profile.started` | Written as soon as the script runs |
| `profile.log` | stdout and stderr of the script and helper |
| `profile.status` | `rc=<exit code> timeout=<yes or no>`, written last; a helper exit 0 without a non-empty result is reported as `rc=1`, and a 120 s timeout is `rc=124 timeout=yes` |
| `profile.result` | Helper result: `userId=<id>` on success, `error=<reason>` on failure when the result path is known |

`ProfileSetupMain` reads and writes `Settings.Global.tekit_managed_profile_user`. With no marker and
no managed profile, it creates a managed profile named `tekit` for parent user 0 with the managed
flag and immediately writes the marker. A managed profile without a marker is
`existing_without_marker` and is not adopted. A present marker must name the sole managed profile
of the main user, enabled and not quiet; it is adopted only then. The helper does not set or query a
profile owner, enable or un-quiet a profile, or replace a marker. It waits up to 60 s for the
selected profile to be running, unlocked and initialized. The installer reads the marker in its
`install` phase.

### Managed daemon command

The helper submits the direct command generated by `DaemonLaunch.command(managedSourceDir, id)` on
the engineering-mode page:

```text
/system/bin/env CLASSPATH=<managed source dir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <managed user id>
```

The source directory is the installed managed App's `sourceDir`; it must be whitespace-free. The
command is not stored under `/sdcard`. The helper waits up to 60 s for `pidof tekit-daemon`; the
installer's `daemon` phase observes the process within `daemonSec`.

### appConfig pass-through

`appConfig` is opaque to the installer. The loader keeps the exact source text of the top-level
`appConfig` member when it can slice it, otherwise the JSON re-serialization, and copies that text to
a temporary file. The installer pushes the file and appends `--app-config <remote path>` to the
helper command; it never parses the payload into an installer shape.

The helper reads the file as raw bytes, Base64-encodes them without line wrapping and starts the
managed Primary with `am start -W -n app.tekit/.SettingsActivity --user <id> --es
app.tekit.installer.APP_CONFIG <base64>`. The extra goes only to the managed Primary; the bootstrap
starts and configures no main Companion. A missing, unreadable or larger-than-64 KiB `appConfig`
file fails the bootstrap before the engineering mode is opened.

The App is the only validator. In the managed Primary, `SettingsActivity` hands the extra to
`ProductRuntime.applyInstallerConfig`, which decodes it strictly as `AppConfig` (standard Base64,
strict JSON, unknown fields rejected) and applies it only when `app-state.json` did not exist when
the process started, and at most once per process. A payload that does not decode is logged and
ignored; an existing state record is never overwritten. Absent `AppConfig` fields keep their
defaults, so the payload replaces the whole `config` object.

The successful run prints the serial, the App version, the managed profile user and the daemon pid.

### Installer diagnostics

A failed run needs no manual adb command and writes no files: the CLI prints the failed phase, the
primary error, the helper output when the bootstrap ran, and a filtered logcat tail to stderr.

```text
installer: failed at daemon
tekit-daemon is not running after 120s. The bootstrap helper starts the daemon through
EngineerMode with target=managed; the install likely succeeded but the daemon did not start.
Check the bootstrap log, the tekit_managed_profile_user profile marker and logcat, then rerun.
installer: logcat (last 100 of 100 matching lines, logcat -d -v threadtime -t 4000):
01-01 00:00:01.000  100  200 I ActivityManager: Start proc 4242:tekit-daemon/u0a200 for app.tekit
01-01 00:00:01.010  100  200 E AndroidRuntime: FATAL EXCEPTION: main
```

The device command is `logcat -d -v threadtime -t 4000`: `-t` bounds the read to the most recent
device lines and is supported by the project's Android 9+ target. The installer keeps the lines
matching `tekit-adb`, `tekit-daemon`, `app.tekit`, `AndroidRuntime`, `ActivityManager` or
`PackageManager`, then prints the last 100 of them. When the bootstrap phase failed, its command,
exit status, stdout and stderr are printed before the logcat tail.

A failed logcat read never hides the installer error: the report keeps the primary message and adds
`installer: logcat unavailable: <reason>`. The same applies when adb was not resolved yet, for
example when the APK is missing.

## Rewriter

```powershell
# from the project root
node boot/rewriter/index.js
node boot/rewriter/index.js --config C:\path\to\rewriter.json
```

The rewriter is a separate host process. It logs the config path, the enabled mock count, the
upstream state and the enabled listen addresses. `SIGINT` and `SIGTERM` close the listeners; idle
connections close immediately and active connections are cut after a 3 s grace period.

### Rewriter config

| Field | Meaning |
| --- | --- |
| `listen.httpPort` | HTTP port, default `80`; `null` disables the HTTP listener. |
| `listen.httpsPort` | HTTPS port, default `443`; `null` disables the HTTPS listener. |
| `listen.privatePort` | Private TLS port for the Boot Network status and passthrough API, default `44752`; `null` disables the private listener. At least one of the three listeners must be enabled. |
| `cert` | Combined PEM with the private key and certificate chain, used as both `key` and `cert` for HTTPS and the private listener. Default `../../develop/release/cert/iflytek.pem` in the source tree and `../../cert/iflytek.pem` in the package, resolved against the config directory first. The release package ships this file at `tekit/cert/iflytek.pem`. Required when `httpsPort` or `privatePort` is enabled. |
| `mocks` | Per-route booleans, default `true`. `false` makes that route unmatched, so the request goes upstream or answers 404. |
| `upstream` | Default `true`; `false` answers an unmatched request with 404 instead of forwarding it. |

Unknown top-level fields, unknown `listen` fields, unknown mock names and wrong types are rejected
with a `config:` error. Port `0` binds an ephemeral port. A missing, empty or unparseable PEM is a
`cert:` error.

### Rewriter routes

Matching is case-insensitive host plus exact path; the query string is ignored, the first matching
route wins, and a route whose toggle is `false` does not match.

| Host | Path | Action | Toggle |
| --- | --- | --- | --- |
| `api.changyan.com` | `/mdm/sendMessageV3` | Empty MDM success JSON | `sendMessage` |
| `api.changyan.com` | `/mdm/checkCodeV3` | Empty MDM success JSON | `checkCode` |
| `api.changyan.com` | `/mdm/dev/insertViolationRecord` | Empty MDM success JSON | `insertViolationRecord` |
| `api.changyan.com` | `/mdm/uploadViolationV4` | Empty MDM success JSON | `uploadViolation` |
| `api.changyan.com` | `/mdm/dev/queryApplicationByConditionV7` | `403 Forbidden` | `queryApplication` |
| `api.changyan.com` | `/mdm/loginWayV3` | Rewrite the origin answer to set `data.isMessageLogin=1` | `loginWay` |
| `api.changyan.com` | `/mdm/teaManage/getTeaManageData` | Embedded `mock/teamanage.json` | `teaManage` |
| `api.changyan.com` | `/mdm/getUserStrategyListV4` | Embedded `mock/user.json` | `userStrategy` |
| `api.changyan.com` | `/mdm/getDevStrategyListV4` | Embedded `mock/dev.json` | `devStrategy` |
| `api.changyan.com` | `/mdm/site/getLatestWOBSiteListV6` | Embedded `mock/wob.json` | `wobSite` |
| `api.changyan.com` | `/mdm/site/getAppSiteV1` | Embedded `mock/appsite.json` | `appSite` |
| `dcp.changyan.com` | `/dcp-upload/upload` | `{"code":200,"message":"","data":""}` | `dcpUpload` |
| `csmp.changyan.cn` | `/admin/v3/log/upload` | `{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` | `csmpUpload` |

Unmatched requests are forwarded to their origin by the same scheme as the listener (HTTPS to
HTTPS, HTTP to HTTP), with hop-by-hop headers stripped and the response streamed back. There is no
host allowlist. Origin errors and a 30 s timeout answer `502 Bad Gateway`. HTTP upgrade requests are
not proxied.

### Rewriter private API

The private listener is a TLS listener on `listen.privatePort` using the same combined PEM and
default SNI context as HTTPS. It answers the request itself: the private paths do not match a mock
route and are never forwarded upstream except through the explicit passthrough frame. The device App
pins the rewriter certificate and reads the status document to prove that it reaches the boot
network; it then sends the signed V7 request to the passthrough path so the public
`queryApplication` 403 route is not used.

| Method | Path | Response |
| --- | --- | --- |
| `GET` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` | `200`, `application/json;charset=utf-8`, body `{"network":"tekit","role":"boot","version":1}` |
| `POST` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` | `200`, `application/json;charset=utf-8`, `{status, headers, bodyBase64}` |
| other | the same paths | `405 Method Not Allowed` |
| any | every other path | `404 Not Found` |

## Build mocks and tests

The rewriter embeds five mock bodies so a release package needs no `mock/` directory. The bodies
come from the project's `mock/*.json`:

```powershell
Set-Location boot
node scripts/build-mocks.js
node --test
```

`node scripts/build-mocks.js` writes `rewriter/mock.data.js`; run it after changing `mock/`. It also
runs automatically inside `node tools/release/package.js`. `node --test` runs the installer and
rewriter unit tests; the rewriter tests bind port 0 only. `npm test` in `boot/` runs the same build
step before `node --test`.

## Composite release package

`node tools/release/package.js` (from the project root) builds the signed APK and the archive
`develop/release/out/tekit-<versionName>-<versionCode>.tar.zst`; its contents, checksums and Gitee
volumes are described in `docs/implementation/release.md` of the source tree. The archive root is `tekit/`:

```text
tekit/
  boot/                 installer/, rewriter/, scripts/, package.json, config.example/
  cert/iflytek.pem      combined PEM (private key and chain) for both rewriters
  update/tekit.apk      signed release APK
  README.txt
  SHA256SUMS
```

The staged `boot/` excludes tests, `node_modules`, a local `boot/config/` and build output, and the
packaging step rewrites the example certificate path to the package-local `../../cert/iflytek.pem`.

Run it on a host with Node.js 20+, adb and a device:

```powershell
tar -xf (Get-Item develop\release\out\tekit-*.tar.zst)
Set-Location tekit
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
# edit boot/config/installer.json; "apk" can be omitted because update/tekit.apk is present
node boot/installer/index.js

Copy-Item boot/config.example/rewriter.json boot/config/rewriter.json
# the example already points at ../../cert/iflytek.pem; edit only to replace it
node boot/rewriter/index.js
```

The package's `README.txt` repeats these steps and records the APK and signing-certificate
SHA-256 values. `--skip-build` repackages an existing release APK without running Gradle.
