# tekit boot host suite

Pure JavaScript host tools for tekit, run with Node.js 20 or newer. There are no third-party
dependencies and no host shell scripts: the installer and the rewriter are CommonJS programs that
run on the build machine, never on the device.

| Tool | Entry | Role |
| --- | --- | --- |
| Installer | `node boot/installer/index.js` | Deploys Primary into a new or verified tekit work profile, checks readiness and installation, and reports optional Daemon startup assistance |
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
APK path, serial, timeouts, Companion setup choice and appConfig from its config. The rewriter takes the listen ports,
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

On a compatible Android 9 device, unlock Main User, dismiss the lock screen and leave Main User in
the foreground. Authorize the host's ADB connection on the device. Run the installer with the signed
APK. Bootstrap uses the profile named by `Settings.Global.tekit_managed_profile_user`. When the
setting is absent, Bootstrap requests a new work profile from Android. It records the returned user
ID before installing Primary or registering its Profile Owner. Android policy governs creation.

```powershell
# from the project root
node boot/installer/index.js
node boot/installer/index.js --config C:\path\to\installer.json
```

`--help` prints the usage. The run exits 0 after verifying the Primary deployment, including when
the Daemon assistance phase reports a warning. A deployment failure exits 1 and reports the failed
phase, the error and a filtered logcat tail to stderr.

### Installer config

| Field | Meaning |
| --- | --- |
| `apk` | Optional APK path, absolute or relative to the config file, the project root or the working directory. Default: the nearest ancestor of the installer that contains `update/tekit.apk` (the package root); when no ancestor does, `<project>/update/tekit.apk`. The source tree has no such file by default, so set `apk` there. |
| `serial` | Optional adb serial. Required when more than one device is online; `null` or omitted means no serial, and a blank or non-string value is rejected. |
| `installCompanion` | Optional boolean, default `true`. Set it to `false` on first install to leave Companion setup to the user. Primary saves this choice once. Reinstalling Primary preserves the saved setup intent and any installed Companion. |
| `appConfig` | Optional opaque JSON value passed unchanged to the managed Primary's `SettingsActivity` by the helper. The installer never decodes it. |
| `timeouts` | Optional object overriding `deviceSec` (30), `unlockSec` (120), `pushSec` (120), `bootstrapSec` (300) and `daemonSec` (120). Unknown keys and non-positive values are rejected. The example config sets `bootstrapSec` to 300. |

The installer accepts UTF-8 with or without a byte order mark (BOM), and UTF-16LE or UTF-16BE
with a BOM. Invalid byte sequences stop installation before device selection.
The loader reads `apk`, `serial`, `timeouts`, `installCompanion` and `appConfig` and ignores other top-level members.
Relative `apk` paths are tried against the config directory, the project root and the working
directory, and the first existing file wins.

### Installer phases

| Phase | What it does | Pass condition |
| --- | --- | --- |
| `device` | Copies the selected APK to a temporary directory for this run and reads the copy's size and SHA-256. Resolves adb (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk`, `PATH`), waits for the selected device and reads its model, build, SDK and ABI. | The APK copy is readable and exactly one device matches the selection. |
| `unlock` | Reads Main User and lock screen state from `dumpsys user` and `dumpsys window policy`. Repeats the check before Bootstrap. | Main User reports `RUNNING_UNLOCKED` (or `3`) within `unlockSec`. If the policy dump reports lock screen state, it must report that the lock screen is dismissed. The helper confirms the lock screen state on the device. |
| `push` | Pushes the APK to `/data/local/tmp/tekit-installer-<token>.apk`. With `appConfig`, pushes its JSON text (the exact source text when available) to `/data/local/tmp/tekit-installer-<token>-app-config.json`. Each invocation generates its own token. | Every requested push exits 0 |
| `bootstrap` | Runs the pushed APK's `BootstrapMain` through `app_process` as UID 2000. Sets the staged APK path in `CLASSPATH` and the APK argument. Supplies `--daemon-wait-ms <milliseconds>` and, when configured, `--app-config <path>`. | Exactly one valid `primary-ready` result is received. A helper timeout after that result is recorded as an assistance timeout. A nonzero helper exit fails deployment. |
| `install` | Compares the SHA-256 in Bootstrap's deployment receipt with the APK selected in the device phase. | The digests match. The receipt identifies Android version code `110` and name `tekit`. The installer reports the profile user and the independent product version. |
| `daemon` | Reads Bootstrap's Daemon assistance result from its standard output. | On successful helper exit, exactly one `daemon-assist session-ready user=<id>` result follows the deployment receipt and names the same profile user. Other outcomes leave the session status unknown and produce a warning. |
| `done` | Records verified Primary deployment | The required deployment phases passed |

The host pushes the same copy it hashed, even if a build replaces the configured APK while the
installer waits for the device to unlock. Allow room for one APK in the host temporary directory.
The host converts `daemonSec` to milliseconds, rounds up and clamps the observation budget to
`1..2147483647`. The `bootstrapSec` timeout bounds the whole helper call.
On failure the remaining phases are marked `skipped`. The host cleans up its temporary directory
and attempts to remove each remote path it pushed to, including partially transferred files.
A caller running Bootstrap directly owns its input files. Use the helper output and filtered logcat
for diagnosis.

Ctrl+C requests cancellation. The CLI checks for it between operations, so a synchronous ADB
call may need to finish first. On cancellation it preserves any Bootstrap output, attempts staging
cleanup and exits with status 130. Changes already applied on the device stay in place.

### Bootstrap sequence

The device helper `app.tekit.adb.BootstrapMain` runs as uid 2000 from the pushed APK. In order it:

1. Checks Main User and reads the metadata for the `app.tekit` base APK.
2. Uses the stored user ID or asks Android to create a work profile and immediately stores the new
   user ID. The 14-package retention list applies to new profiles.
3. Installs Primary and verifies that the target user has a single base APK matching the staged
   SHA-256. Bootstrap checks Profile Owner registration and applies the deployment permissions.
   It opens Primary Settings through Android 9's Activity Manager with a request for the selected
   user and compiled product version, the Companion setup choice and any installer appConfig. The launch and receipt check
   share a 30-second deadline.
   If Primary reports that it cannot prepare the product record, Bootstrap stops immediately.
   Settings displays the local error. The installer receives the affected user ID and failure category.
   After Settings confirms startup, Bootstrap rechecks the APK digest and requires the same path.
   It verifies the deployment grants, Main User unlock state, profile pointer, profile availability
   and owner authority before emitting a [deployment receipt](../docs/implementation/protocol.md#bootstrap-回执).
4. Assists Daemon startup on the engineering-mode page and reports whether Primary observed a ready
   Daemon session.

Android owns the profile and its management state. If Android refuses creation or an operation on
the stored target fails, Bootstrap reports a deployment failure. On retry, a saved user ID is used
again.
With `installCompanion: false` in the top-level installer config, the host passes `--no-companion` to Bootstrap.
Primary saves the manual setup choice before starting its Daemon connection. To install Companion
later, open Network or Maintenance in Primary while Daemon is connected.

### Engineering-mode page

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and reports output in a `Command result:` area. The
helper opens the page, enters one command and presses `start_btn1`; an `END` button is pressed once
to finish a running command. The automator leaves the page after submitting and presses Home.

### Managed daemon command

The helper submits the direct command generated by `DaemonLaunch.command(managedSourceDir, id)` on
the engineering-mode page:

```text
/system/bin/env CLASSPATH=<managed source dir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <managed user id>
```

The source directory is the installed managed App's `sourceDir`; it must be whitespace-free. The
command is not stored under `/sdcard`. A `session-ready` result records that Primary observed a
ready Daemon session for the deployed profile during Bootstrap. A helper result of `unverified`
or `failed` leaves the session status unknown.

### appConfig pass-through

`appConfig` is opaque to the installer. The loader keeps the exact source text of the top-level
`appConfig` member when it can slice it, otherwise the JSON re-serialization, and copies that text to
a temporary file. The installer pushes the file and appends `--app-config <remote path>` to the
helper command; it never parses the payload into an installer shape.

The helper reads the file as raw bytes, Base64-encodes them without line wrapping and passes them
to the managed Primary's `SettingsActivity` in the `app.tekit.installer.APP_CONFIG` extra. Companion
configuration is handled by Companion setup. A missing, unreadable or larger-than-64 KiB `appConfig`
file fails Bootstrap during input validation.

In Primary, `SettingsActivity` passes the extra to `PrimaryRuntime.prepareSettings` only when
the startup request matches the current Managed Profile and Android package version code. While
the product record has `installerConfigPending=true`, Settings preparation clears that field and
saves the configuration in the same write. A valid payload replaces the whole `config` object, using
defaults for omitted fields. An absent, empty, or invalid payload keeps the current configuration.
If preparation stops before the save commits, a rerun can retry even after Primary restarts.
[Installer configuration](../docs/implementation/state.md#installer-configuration)

The successful run prints the serial, product version and Android package version code (for example,
`app.tekit 3.0.0 (versionCode 110)`), Managed Profile user and the Daemon session observation.

### Installer diagnostics

A failure report includes the failed phase, the error, the helper output if the helper ran and a
filtered logcat tail on stderr. For example, a helper timeout before Primary reports readiness can
produce this message.

```text
installer: failed at bootstrap
the bootstrap helper did not report verified Primary readiness within 300s.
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
`develop/release/out/tekit-<productVersion>-110.tar.zst`; its contents, checksums and Gitee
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

Run it on a host with Node.js 20+ and adb after unlocking Main User and authorizing the host on the
device. Enable and unlock the work profile first if reusing one.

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
