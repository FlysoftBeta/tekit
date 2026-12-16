# bootstrap-helper

Implementation contract for the device bootstrap helper (`tekit-adb`), the uid-1000 profile helper,
their scripts and shared-storage channels, and the initial install/profile setup sequence. Platform
constraints are in [`primitives/03-install.md`](../primitives/03-install.md),
[`primitives/06-engineer-mode.md`](../primitives/06-engineer-mode.md),
[`primitives/07-hidden-api.md`](../primitives/07-hidden-api.md),
[`primitives/12-acl.md`](../primitives/12-acl.md). The host-side installer that invokes this helper
is documented in [boot/README.md](../../boot/README.md); the shipped release package is in
[release.md](release.md); the daemon it starts is in [daemon.md](daemon.md).

Device-only verification boundaries are in
[`architecture/limits.md`](../architecture/limits.md).

Code: [`BootstrapMain.kt`](../../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt),
[`BootstrapScripts.kt`](../../adb/src/main/kotlin/app/tekit/adb/BootstrapScripts.kt),
[`SelfRowCommand.kt`](../../adb/src/main/kotlin/app/tekit/adb/SelfRowCommand.kt),
[`ShellInstaller.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellInstaller.kt),
[`ShellSettings.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellSettings.kt),
[`ShellAppOps.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellAppOps.kt),
[`ShellPermissions.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellPermissions.kt),
[`ShellCommands.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellCommands.kt),
[`ShellContext.kt`](../../adb/src/main/kotlin/app/tekit/adb/ShellContext.kt),
[`SystemPackageFilter.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/SystemPackageFilter.kt),
[`ProfileSetup.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileSetup.kt),
[`ProfileSetupRules.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileSetupRules.kt),
[`ProfileDevices.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileDevices.kt),
[`ProfileSetupMain.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/ProfileSetupMain.kt),
[`DaemonLaunch.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt).

## `BootstrapMain` entry

`BootstrapMain.main(args)` runs as uid 2000 (`tekit-adb`) and accepts:

```text
BootstrapMain <apk> [--app-config <path>]
```

The APK argument may be omitted when `CLASSPATH` names the pushed APK. A second APK argument, an
unknown option, or a duplicate/blank `--app-config` fails. `--app-config` is read as raw bytes and
Base64-encoded with `NO_WRAP`; a missing, unreadable or larger-than-64 KiB file fails the bootstrap
before the engineering mode opens. The bootstrap never decodes the payload. Invalid options exit 1;
a successful run exits 0.

Process setup: main looper, process name `tekit-adb`, `ShellContext.systemContext()` for the package
manager, and `ShellContext.shellContext(system)` (the `com.android.shell` package context) for
settings and AppOps. Settings/AppOps calls are attributed to `com.android.shell`; the system Context
is used only for PackageManager metadata and verification.

`Bootstrap.run(apkPath, appConfigBase64)` order:

1. Read `ApkMetadata` from the APK and require `packageName == app.tekit`; log version, size, MD5 and
   signer.
2. Build the self `APP_INFO` row and submit the row script through the engineering-mode page.
3. Ensure the main-user `install_whitelist` contains `app.tekit`.
4. Install the APK in the main user via `ShellInstaller` (target user 0).
5. Read the main installed source directory; write the main user's `FLAG_SYSTEM` package names to
   `/sdcard/tekit/system-packages.txt`.
6. Create or adopt the managed profile with the `ProfileSetupMain` helper via `profile.sh`.
7. Install the same APK in the managed user via `ShellInstaller`.
8. Read and verify the managed installed source directory.
9. Grant both storage permissions in the managed user; grant the managed App's
   `android:activate_vpn` AppOp before launch.
10. Start the managed Primary `SettingsActivity` with the optional appConfig extra.
11. Submit the direct daemon command for the managed user and wait for `pidof tekit-daemon`.
12. Configure the main Companion: storage permissions, VPN AppOp and accessibility service.
13. Verify both installs and delete the pushed APK when it is under `/data/local/tmp` (scripts and
    logs under `/sdcard/tekit` remain).

The main Companion is installed but not started; the bootstrap configures its AppOp and enables its
accessibility service. The managed Primary obtains its own `VpnService.prepare` consent; the AppOp
write is separate from that consent. No profile owner is set or queried.

### Shared-storage channel

`BootstrapChannel.DIR = /sdcard/tekit`. The helper writes scripts and reads results; the engineering
mode page is a command launcher.

| Path | Content |
| --- | --- |
| `row.sh` | The self-row script submitted on the page |
| `row.started` | Written first by the script |
| `row.log` | stdout/stderr of the row command |
| `row-check.log` | The `content query` result |
| `row.status` | `rc=<n> present=yes|no`, written last |
| `system-packages.txt` | Main-user `FLAG_SYSTEM` package names, sorted and deduplicated, one per line |
| `profile.sh` | The profile setup script submitted on the page |
| `profile.started` | Written first by the script |
| `profile.log` | stdout/stderr of the script and helper |
| `profile.status` | `rc=<n> timeout=yes|no`, written last |
| `profile.result` | `userId=<id>` or `error=<reason>` |

The two page commands are `/system/bin/sh /sdcard/tekit/row.sh` and
`/system/bin/sh /sdcard/tekit/profile.sh`. A run removes the stale output files (status, started,
logs, `system-packages.txt`, result) before writing the scripts. A missing `started` marker means the
page did not run the script; a missing status marker means it started but did not finish. The helper
waits for the status file and carries the tail of the log in a failure.

The engineering-mode automation (`EngineerModeAutomator` + `UiAutomationSource`) opens the vendor
activity, enters the command, presses `start_btn1`, leaves the page and reports `DONE`; completion is
read from the files, never from page text. The page splits on whitespace, so the installed APK
directory must be one token and no quoting is available.

### Self row command

`SelfRowCommand.fromApk` builds the row with:

- `appId = 1922656`, `name = tekit`, `packageName = app.tekit`;
- `downloadUrl = https://api.changyan.com/tekit/apk/<md5>.apk`;
- `type = 0`, `size`, `versionCode`, `versionName`, signer MD5, APK MD5, `rating = 5.0`;
- version name from the APK is quoted for the shell when it contains spaces or shell characters.

The row script runs the `content` CLI as uid 1000 from the engineering-mode page:
`content query` with `PACKAGE_NAME='app.tekit'`; if present, `content update` with all binds,
otherwise `content insert`. The script records `rc` and whether the query returns `app.tekit`, and
the helper requires `rc=0 present=yes`. The self row and install whitelist are the initial main-user
registration; the daemon re-asserts them (with the borrowed display identity) when the main Companion
attaches (see [mdm.md](mdm.md)).

### Whitelist and install

`ensureInstallWhitelist` reads `Settings.Global.install_whitelist`, splits on `;`, drops empty
entries and, when `app.tekit` is absent, writes the entries plus `app.tekit` in the wrapped `;a;b;`
shape. `ShellInstaller.install(apk, app.tekit, userId)` creates a PackageInstaller session as the
shell uid with `MODE_FULL_INSTALL`, package name, size, replace/downgrade flags, installer name
`com.android.packageinstaller` and the target user. It writes `base.apk`, commits with a local
`IIntentSender` and waits up to 120 s. `STATUS_PENDING_USER_ACTION` is a failure naming the
whitelist/installer; other non-success statuses fail. The session owner is the shell uid, not the
daemon's uid 1000.

`ShellPermissions.grantStorage(userId)` grants `READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE`
through `IPackageManager.grantRuntimePermission` to `app.tekit` in the user. The grants run for both
users: the Companion in the main user and the Primary in the managed profile.

### AppOp and main Companion configuration

`ShellAppOps.allowVpn(shellContext, app.tekit, userId)` sets `android:activate_vpn` to
`MODE_ALLOWED`. It reads the package's main-user UID through the shell package manager, maps the
app id into the target user (`userId * 100000 + mainUid % 100000`) and calls the hidden
`AppOpsManager.setMode` (string or int overload) reflectively on the shell Context's manager. A
refusal is a failure; no `appops` CLI fallback exists. The managed AppOp is set before the managed
Primary starts; the main Companion's AppOp is set in `configureMainCompanion`.

`configureMainCompanion` also grants the main storage permissions and enables tekit's accessibility
component: it reads `enabled_accessibility_services`, adds `app.tekit/app.tekit.EngineerModeActivationService`
when absent, writes the colon list and sets `accessibility_enabled=1`.

### Managed Primary and daemon launch

The managed Primary is started as
`am start -W -n app.tekit/.SettingsActivity --user <id> [--es app.tekit.installer.APP_CONFIG <base64>]`
via `ShellCommands.startApp`; a nonzero exit or an `Error:` line fails. `SettingsActivity` applies a
valid appConfig only on a fresh install (see [state.md](state.md)).

The daemon command is built by `DaemonLaunch.command(managedSourceDir, userId)`:

```text
/system/bin/env CLASSPATH=<sourceDir> /system/bin/app_process /system/bin \
  --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
```

The source directory must be non-blank and whitespace-free; the user id must be in `1..99999`. The
command is submitted on the engineering-mode page and is not stored under `/sdcard`. The helper
waits for a `pidof tekit-daemon` result within 60 s. The daemon then validates the target as a
managed profile of user 0 and attaches to the managed App; the App's manual activation uses the same
`DaemonLaunch` command (`DaemonCommand`) with the installed source directory and the App's own
target user.

## Profile setup helper

`ProfileSetupMain` is the uid-1000 one-shot helper started from the installed main-user APK. It
accepts `--packages <file> --result <path>` in either order, each flag once, with non-blank values.
A malformed invocation tries to write the failure to the result path when one can be found. The
helper requires `Process.myUid() == 1000`; it uses the system Context, `ProviderClient` and main-user
`SettingsStore`, and never uses the App session or bridge.

`ProfileSetup` decision (`ProfileSetupRules.decide(parentUserId = 0, users = profiles(0), marker)`):

| Marker | Profiles of user 0 | Action |
| --- | --- | --- |
| absent | no managed profile | `CREATE` |
| absent | at least one managed profile | conflict `existing_without_marker` |
| invalid marker | any | conflict `marker_invalid` |
| valid marker | no managed profile | conflict `profile_missing` |
| valid marker | more than one managed profile | conflict `multiple` |
| valid marker | sole managed profile has another id | conflict `profile_mismatch` |
| valid marker | sole managed profile disabled/quiet | conflict `disabled`/`quiet` |
| valid marker | sole managed profile matches, enabled, not quiet | `ADOPT` |

`CREATE` calls the hidden `createProfileForUserEvenWhenDisallowed(name = "tekit", flags =
FLAG_MANAGED_PROFILE, parent = 0, disallowedPackages)`, validates the returned user id, writes the
marker immediately, then starts the user if not running (`startUserInBackground`) and polls up to
60 s (500 ms interval) until running, unlocked and initialized. The disallowed package list is the
main user's `FLAG_SYSTEM` packages minus the retained list. The retained 14 are `android`,
`android.auto_generated_rro__`, `android.ext.shared`, `android.ext.services`,
`com.android.providers.settings`, `com.android.packageinstaller`, `com.android.webview`,
`com.android.providers.media`, `com.android.documentsui`, `com.android.externalstorage`,
`com.android.providers.downloads`, `com.android.settings`, `com.android.keychain` and
`com.sprd.engineermode`; an updated system app keeps `FLAG_SYSTEM`, so it remains subject to
the filter. The list is sorted and deduplicated. The helper leaves a created profile, marker and
lists in place on failure; it never enables or un-quiets a profile and never replaces an existing
marker.

`profile.sh` removes the result and status files, writes `profile.started`, launches the helper in
the background and waits up to 120 s, writing `rc=<n> timeout=no` when the helper exits or
`rc=124 timeout=yes` and killing it on timeout. A zero helper exit without a non-empty result is
reported as `rc=1`. On success the result file contains `userId=<id>`; the bootstrap requires
`rc=0 timeout=no` and a valid `userId` in `1..99999`. A failure result is `error=<single-line
reason>`.

The helper uses `SettingsStore` (main user) for the marker:
`Settings.Global.tekit_managed_profile_user`, written as the decimal user id immediately after
creation and read before decision. The marker is also read by the daemon's
`managedProfile.delete` and the Companion's automatic activation target. No profile owner is set or
queried; `ProfileDevices` uses `getProfiles`, `canAddMoreManagedProfiles`,
`createProfileForUserEvenWhenDisallowed`, `startUserInBackground`, `isUserRunning`,
`isUserUnlocked` and, for deletion, `removeUserEvenWhenDisallowed`.

## Profile install and initial daemon

After the helper returns the managed user id, the bootstrap installs the pushed APK into that user
with `ShellInstaller`, reads the installed `app.tekit` source directory through the hidden package
service for the target user, grants the target's storage permissions and `activate_vpn` AppOp,
starts the managed Primary with the appConfig extra, and submits the daemon command. The daemon's
`DaemonMain boot <id>` run attaches to the managed Primary; the App's handshake pushes the initial
policy and the main-scope Ensure engine writes the main-user settings, the auto-activation mirror
and (via the companion attach) the main self row and display baseline. The bootstrap itself writes
the initial self row, install whitelist, initial main Companion settings/permissions and the main
accessibility component.

## Upgrade notes

- The shared-storage paths, script/status/result formats (`rc=`, `present=`, `timeout=`,
  `userId=`, `error=`) and the 120 s/profile 60 s waits are a contract between the device helper, the
  engineering-mode automation, the profile helper and the host installer. A format change requires
  all of them in one release.
- The profile marker is the decimal managed user id in
  `Settings.Global.tekit_managed_profile_user`. The helper writes it on creation; the daemon reads it
  through the main-user settings provider, and `managedProfile.delete` clears it only when it names
  the deleted target.
- The profile decision is pure and fail-closed: a marker is required to adopt, a managed profile
  without a marker is not adopted, and a valid marker must name the sole managed profile enabled and
  not quiet. `ProfileSetupRules` conflict names are part of the diagnostic output.
- `disallowedPackages` is the `FLAG_SYSTEM` set minus the retained 14. A new retained package or a
  changed package filter changes the created profile's package set and belongs in
  `SystemPackageFilter`.
- The bootstrap installs with the shell uid and package-installer name; the daemon installs with
  uid 1000 and the same package-installer name. Both rely on `install_whitelist` and the session
  installer identity. `app.tekit` is added to the whitelist by the bootstrap and re-asserted by the
  daemon self registration/update paths.
- `android:activate_vpn` is granted through AppOps; the App obtains `VpnService.prepare` consent
  itself. The bootstrap does not grant or bypass consent.
- The appConfig extra is opaque to the bootstrap and installer, Base64-encoded by the helper, and
  validated/applied only by the Primary's `ProductRuntime.applyInstallerConfig` on a fresh record.
  The payload limit is 64 KiB before Base64.
- The helper sets no profile owner, does not query one, and does not send an MDM refresh for the
  profile. A new profile lifecycle step belongs in `ProfileSetup`/`ProfileSetupMain` and its scripts.

## Code paths

| Path | Role |
| --- | --- |
| `adb/.../BootstrapMain.kt` | Entry, ordered bootstrap, appConfig, channel writes |
| `adb/.../BootstrapScripts.kt` | Paths, row/profile scripts, status parsing, system package selection |
| `adb/.../SelfRowCommand.kt` | Self `APP_INFO` row and `content` command |
| `adb/.../ShellInstaller.kt` | Shell-owned PackageInstaller session |
| `adb/.../ShellSettings.kt`, `ShellAppOps.kt`, `ShellPermissions.kt`, `ShellCommands.kt`, `ShellContext.kt` | Settings, AppOps, permissions, CLI, Contexts |
| `daemon/.../ProfileSetupMain.kt`, `profile/ProfileSetup*.kt`, `profile/ProfileDevices.kt`, `profile/SystemPackageFilter.kt` | Profile helper and rules |
| `protocol/.../DaemonLaunch.kt` | Direct daemon command and `LOG_BUFFER_PATH` |
| `boot/installer/*` | Host installer phases and diagnostics (see `boot/README.md`) |
