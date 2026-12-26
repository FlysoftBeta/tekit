# tekit boot host suite

Pure JavaScript host tools for tekit, run with Node.js 20 or newer. There are no third-party
dependencies and no shell scripts: the installer, hydrate and rewriter are CommonJS programs that
run on the build machine, never on the device.

| Tool | Entry | Role |
| --- | --- | --- |
| Installer | `node boot/installer/index.js` | Pushes the App APK and the opaque `appConfig`, runs the device-side `tekit-adb` helper, verifies `app.tekit` and waits for `tekit-daemon` |
| Hydrate | `node boot/hydrate/index.js` | Uses the installed App APK, runs the device-side hydrate helper, and checks that `tekit-daemon` exists |
| Rewriter | `node boot/rewriter/index.js` | Answers the OEM MDM cloud routes, rejects the application-list query, forwards every other request upstream, and serves the private status and passthrough API |

The composite release package carries this directory under `tekit/boot/`. The end-to-end bootstrap
flow, the device helper and its failure modes are in `docs/bootstrap.md` of the source tree.

## Layout

| Path | Role |
| --- | --- |
| [`installer/index.js`](installer/index.js) | Installer entry: `--config`, `--help` |
| [`installer/pipeline.js`](installer/pipeline.js) | Phases, helper invocation, diagnostics |
| [`installer/config.js`](installer/config.js) | Config envelope, APK default, timeouts |
| [`installer/adb.js`](installer/adb.js) | adb discovery and argv wrapper |
| [`hydrate/index.js`](hydrate/index.js) | Hydrate entry: `--config`, `--help` |
| [`hydrate/pipeline.js`](hydrate/pipeline.js) | Hydrate phases, helper invocation, diagnostics |
| [`hydrate/config.js`](hydrate/config.js) | Hydrate config envelope and timeouts |
| [`rewriter/index.js`](rewriter/index.js) | Rewriter entry: `--config`, `--help` |
| [`rewriter/routes.js`](rewriter/routes.js) | Route table and per-route toggles |
| [`rewriter/server.js`](rewriter/server.js) | HTTP, HTTPS and private TLS listeners |
| [`rewriter/private.js`](rewriter/private.js) | Private status path and the bounded passthrough handler |
| [`rewriter/upstream.js`](rewriter/upstream.js) | Unmatched requests to their origin |
| [`rewriter/cert.js`](rewriter/cert.js) | Combined PEM loader for HTTPS and the private listener |
| [`rewriter/mock.data.js`](rewriter/mock.data.js) | Generated mock bodies |
| [`scripts/build-mocks.js`](scripts/build-mocks.js) | `mock/*.json` to `rewriter/mock.data.js` |
| [`config.example/`](config.example) | Example installer, hydrate and rewriter configs |
| [`rewriter/README.md`](rewriter/README.md) | Rewriter reference |

## Configuration

All three tools read JSON; the only switches are `--config <path>` and `--help`. The installer takes
the APK path, serial, timeouts and appConfig from its config; hydrate takes the serial and timeouts;
the rewriter takes the listen ports, certificate, mock toggles and upstream switch from its config.

- Installer default: `boot/config/installer.json`, resolved from this directory. The file is not
  committed; create it from [`config.example/installer.json`](config.example/installer.json).
- Hydrate default: `boot/config/hydrate.json`. The file is optional; when absent, hydrate uses
  `serial = null` and the default timeouts. Create it from
  [`config.example/hydrate.json`](config.example/hydrate.json) when a serial or custom timeouts are
  needed.
- Rewriter default: `boot/config/rewriter.json`, searched relative to the working directory, this
  directory and the project root. Create it from
  [`config.example/rewriter.json`](config.example/rewriter.json).
- Rewriter certificate: in the source tree the example reads the combined PEM through
  `../../develop/release/cert/iflytek.pem` (gitignored). The packaging step rewrites it to
  `../../cert/iflytek.pem`, which is the package-local `cert/iflytek.pem`.

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
Copy-Item boot/config.example/hydrate.json boot/config/hydrate.json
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
| `appConfig` | Optional opaque JSON value passed to the App unchanged. The installer never decodes it. |
| `timeouts` | Optional object overriding `deviceSec` (30), `unlockSec` (120), `pushSec` (120), `bootstrapSec` (180) and `daemonSec` (120). Unknown keys and non-positive values are rejected. |

The loader reads `apk`, `serial`, `timeouts` and `appConfig`; other top-level members are ignored.
Relative `apk` paths are tried against the config directory, the project root and the working
directory, and the first existing file wins.

### Installer phases

| Phase | What it does | Pass condition |
| --- | --- | --- |
| `device` | Reads the APK size and SHA-256, resolves adb (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk`, `PATH`), waits for exactly one online device or the configured serial, reads model/build/SDK/ABI | APK is a file; one device selected |
| `unlock` | Polls `adb shell dumpsys user` and `dumpsys window policy`; checked again before the bootstrap | `RUNNING_UNLOCKED` and no lock screen (`mIsShowing`) within `unlockSec` |
| `push` | Pushes the APK to `/data/local/tmp/tekit-install.apk`; with `appConfig`, also pushes its JSON text (the exact source text when available) to `/data/local/tmp/tekit-installer-app-config.json` | Both pushes exit 0 |
| `bootstrap` | Runs `app_process ... app.tekit.adb.BootstrapMain /data/local/tmp/tekit-install.apk [--app-config <path>]`; the helper submits `/system/bin/sh /sdcard/tekit/row.sh` and waits for `/sdcard/tekit/row.status` | Helper exits 0 within `bootstrapSec` |
| `install` | Finds the base APK for Android user 0, reads its SHA-256 and queries package metadata | The installed base APK matches the input SHA-256; the version is recorded when readable |
| `daemon` | `pidof tekit-daemon`, then `dumpsys activity processes` | A daemon pid appears within `daemonSec` |
| `done` | Records completion | All previous phases passed |

On failure the remaining phases are marked `skipped`. The pushed APK and appConfig are removed from
the device even when the bootstrap fails; the row files under `/sdcard/tekit` are kept.

### Device row channel

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and reports output in a `Command result:` area. The
helper therefore writes `/sdcard/tekit/row.sh` on the device and submits only
`/system/bin/sh /sdcard/tekit/row.sh`. The script writes:

| File | Content |
| --- | --- |
| `row.started` | Written as soon as the script runs |
| `row.log` | stdout and stderr of the row command |
| `row-check.log` | The `content query` result used to decide between update and insert |
| `row.status` | `rc=<exit code>` and `present=<yes or no>`, written last even when the row command failed |

The helper requires `rc=0` and `present=yes`. A missing `row.started` means the page did not run the
script; a missing `row.status` means it started but did not finish. A failure carries the tail of
`row.log`. The engineering-mode page is only a launcher: when it still shows the previous command,
an `END` button is clicked once to return the page to a state that accepts a new command; the click
sends no signal and does not stop the previous process. The helper then enters the short command,
clicks the button once, presses Home and waits for `/sdcard/tekit/row.status`, never for the page.

### appConfig pass-through

`appConfig` is opaque to the installer. The loader keeps the exact source text of the top-level
`appConfig` member when it can slice it, otherwise the JSON re-serialization, and copies that text to
a temporary file. The installer pushes the file and appends `--app-config <remote path>` to the
helper command; it never parses the payload into an installer shape.

The helper reads the file as raw bytes, Base64-encodes them without line wrapping and starts the App
with `am start -W -n app.tekit/.SettingsActivity --es app.tekit.installer.APP_CONFIG <base64>`. A
missing, unreadable or larger-than-64 KiB `appConfig` file fails the bootstrap before the engineering
mode is opened.

The App is the only validator. `SettingsActivity` hands the extra to
`ProductRuntime.applyInstallerConfig`, which decodes it strictly as `AppConfig` (standard Base64,
strict JSON, unknown fields rejected) and applies it only when `app-state.json` did not exist when
the process started, and at most once per process. A payload that does not decode is logged and
ignored; an existing state record is never overwritten. Absent `AppConfig` fields keep their
defaults, so the payload replaces the whole `config` object.

The successful run prints the serial, the installed version and the daemon pid.

### Installer diagnostics

A failed run needs no manual adb command and writes no files: the CLI prints the failed phase, the
primary error, the helper output when the bootstrap ran, and a filtered logcat tail to stderr.

```text
installer: failed at daemon
tekit-daemon is not running after 120s. The install likely succeeded but the daemon did not
start; check activation and logcat. Open the App once so it activates the daemon, make sure the
tekit accessibility service is enabled, then rerun.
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

## Hydrate

```powershell
# from the project root
node boot/hydrate/index.js
node boot/hydrate/index.js --config C:\path\to\hydrate.json
```

Hydrate uses the installed `app.tekit` APK and never pushes, installs or replaces an APK. It runs the
shell-side `HydrateMain` helper and then checks that `tekit-daemon` exists. `--help` prints the
usage. The default config `boot/config/hydrate.json` is optional; when it is absent, hydrate uses
`serial = null` and the default timeouts. An explicitly passed config must exist.

### Hydrate config

| Field | Meaning |
| --- | --- |
| `serial` | Optional adb serial. Required when more than one device is online; `null` or omitted means no serial, and a blank or non-string value is rejected. |
| `timeouts` | Optional object overriding `deviceSec` (30), `unlockSec` (120), `hydrateSec` (240) and `daemonSec` (120). Unknown keys and non-positive values are rejected. |

Hydrate accepts only `serial` and `timeouts`; other top-level fields are rejected.

### Hydrate phases

| Phase | What it does | Pass condition |
| --- | --- | --- |
| `device` | Resolves adb, waits for exactly one online device or the configured serial, reads model/build/SDK/ABI | One device selected |
| `unlock` | Polls `dumpsys user` and `dumpsys window policy`; checked again before the helper | User unlocked and no lock screen within `unlockSec` |
| `package` | Resolves the installed APK from `pm path app.tekit`, then `dumpsys package app.tekit` | The package is installed |
| `hydrate` | Runs `app_process ... app.tekit.adb.HydrateMain <installed apk>` over adb | Helper exits 0 within `hydrateSec` |
| `daemon` | Finds a `tekit-daemon` pid with `pidof`, then `dumpsys activity processes` | A daemon pid appears within `daemonSec` |
| `done` | Records completion | All previous phases passed |

The helper writes tekit's self `APP_INFO` row and install whitelist, unhides and re-enables tekit,
checks the storage permissions without granting them, and submits an internal
`/sdcard/tekit/hydrate.sh` through the engineering mode, then waits for its `hydrate.started`
marker. The script starts `DaemonMain hydrate`. The helper exits 0 only after the package
bring-up actions succeeded and the script was submitted. The hydrate entry forwards to an equal or
newer running daemon and takes over an older holder.
The host does not wait for the App to finish hydration and does not drive the App handshake; a
successful run means the helper exited 0 and a daemon process exists. The App or device continues
the handshake. A normal hydrated App whose daemon was lost can use the same entry: its ordinary
handshake sees `HYDRATING` and calls `system.hydrateComplete`.

On failure the remaining phases are marked `skipped`; the CLI prints the failed phase, the helper
output and a filtered logcat tail, and writes no files.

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
volumes are described in `docs/release.md` of the source tree. The archive root is `tekit/`:

```text
tekit/
  boot/                 installer/, hydrate/, rewriter/, scripts/, package.json, config.example/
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

Copy-Item boot/config.example/hydrate.json boot/config/hydrate.json
# optional: the hydrate command uses serial=null and default timeouts without this file
node boot/hydrate/index.js

Copy-Item boot/config.example/rewriter.json boot/config/rewriter.json
# the example already points at ../../cert/iflytek.pem; edit only to replace it
node boot/rewriter/index.js
```

The package's `README.txt` repeats these steps and records the APK and signing-certificate
SHA-256 values. `--skip-build` repackages an existing release APK without running Gradle.
