# bootstrap-helper

Implementation contract for the device bootstrap helper (`tekit-adb`), the uid-1000 profile helper,
their scripts and shared-storage channel, and the managed-user first-install/profile setup sequence.
Platform constraints are in [`primitives/03-install.md`](../primitives/03-install.md),
[`primitives/06-engineer-mode.md`](../primitives/06-engineer-mode.md),
[`primitives/07-hidden-api.md`](../primitives/07-hidden-api.md),
[`primitives/12-acl.md`](../primitives/12-acl.md). The host-side installer that invokes this helper
is documented in [boot/README.md](../../boot/README.md); the shipped release package is in
[release.md](release.md); the daemon it starts is in [daemon.md](daemon.md).

Device-only verification boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`BootstrapMain.kt`](../../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt),
[`BootstrapScripts.kt`](../../adb/src/main/kotlin/app/tekit/adb/BootstrapScripts.kt),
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
is used for PackageManager metadata and verification.

## `Bootstrap.run`

The ordered device steps:

1. Read the pushed APK's `ApkMetadata` with the system Context and require its package name to be
   `app.tekit`; log version, size, MD5 and signer.
2. Ensure the main-user `Settings.Global.install_whitelist` contains `app.tekit` in the wrapped
   `;a;b;` shape.
3. Prepare `/sdcard/tekit` and run the profile setup script through the vendor engineering-mode page:
   write `profile.sh` from the pushed APK and open the page with `am start -W -n
   com.sprd.engineermode/com.sprd.engineermode.EngineerModeActivity`; the automation enters
   `/system/bin/sh /sdcard/tekit/profile.sh`, presses `start_btn1`, leaves the page and reports
   `DONE`. Completion is read from the status/result files, never from page text.
4. The profile script runs `app.tekit.daemon.ProfileSetupMain --result
   /sdcard/tekit/profile.result` as uid 1000 from the pushed APK. The bootstrap waits for
   `profile.status` and requires `rc=0 timeout=no`, then reads `profile.result` and requires a valid
   `userId=<id>` (1..99999). The helper owns the managed profile, its marker and its readiness wait.
5. Install the same pushed APK into the managed user with a shell-owned `PackageInstaller` session
   (`ShellInstaller.install(apk, app.tekit, managedUserId)`), then read the managed installation's
   source directory through the hidden user-scoped package service and log it.
6. Grant the managed placement both storage permissions (`ShellPermissions.grantStorage(managedUserId)`)
   and set its `android:activate_vpn` AppOp (`ShellAppOps.allowVpn(shellContext, app.tekit,
   managedUserId)`). The App obtains its own `VpnService.prepare` consent separately.
7. Start the managed Primary with `am start -W -n app.tekit/.SettingsActivity --user <managedUserId>`
   and, when present, `--es app.tekit.installer.APP_CONFIG <base64>`; a nonzero exit or an `Error:`
   line fails.
8. Build `DaemonLaunch.command(managedSourceDir, managedUserId)` and submit that command on the
   engineering-mode page; no script or command containing the APK path is staged under `/sdcard`.
   Wait up to 60 s for `pidof tekit-daemon` to report a process.
9. Verify the managed installation again and delete the pushed APK when it is under
   `/data/local/tmp`; scripts and logs under `/sdcard/tekit` remain for diagnostics.

The bootstrap is **managed-only**: it installs, configures and verifies only the managed placement
and starts the managed Primary and daemon. It installs no main Companion, writes no main-user MDM
row, configures no main-user setting or accessibility component, and runs no boot-network check. The
main Companion and main-user configuration belong to `companion.setup`. The host installer verifies
the managed profile and its marker, the managed App and the daemon process; it verifies no main
placement. The storage grant and VPN app op go to the managed placement; the main Companion
receives no storage grant and no current Companion path consumes shared storage. The bootstrap has
no partial rollback: a failure leaves the profile, marker, managed install and daemon in place, and
a rerun reuses them. No profile owner is set or queried.

The bootstrap's shell installation writes one base APK. The daemon's framework install primitive
accepts base plus splits; there is no host split configuration.

### Shared-storage channel

`BootstrapChannel.DIR = /sdcard/tekit`. The helper writes scripts and reads results; the engineering
mode page is a command launcher.

| Path | Content |
| --- | --- |
| `profile.sh` | The profile setup script submitted on the page |
| `profile.started` | Written first by the script |
| `profile.log` | stdout/stderr of the script and helper |
| `profile.status` | `rc=<n> timeout=yes|no`, written last |
| `profile.result` | `userId=<id>` or `error=<reason>` |

The one page command is `/system/bin/sh /sdcard/tekit/profile.sh`. A run removes the stale
status/started/log/result files before writing the script. A missing `started` marker means the page
did not run the script; a missing status marker means it started but did not finish. The helper
waits for the status file and carries the tail of the log in a failure. The page splits on
whitespace, so the pushed APK path must be one token and no quoting is available.

The engineering-mode automation (`EngineerModeAutomator` + `UiAutomationSource`) opens the vendor
activity, enters the command, presses `start_btn1`, leaves the page and reports `DONE`; completion is
read from the files, never from page text.

### Whitelist and install

`ensureInstallWhitelist` reads `Settings.Global.install_whitelist`, splits on `;`, drops empty
entries and, when `app.tekit` is absent, writes the entries plus `app.tekit` in the wrapped `;a;b;`
shape.

`ShellInstaller.install(apk, app.tekit, userId)` requires the target user explicitly, creates a
PackageInstaller session as the shell uid with `MODE_FULL_INSTALL`, package name, size,
replace/downgrade flags, installer name `com.android.packageinstaller` and that target user. It
writes the single `base.apk`, commits with a local `IIntentSender` and waits up to 120 s.
`STATUS_PENDING_USER_ACTION` is a failure naming the whitelist/installer; other non-success
statuses fail. The session owner is the shell uid, not the daemon's uid 1000.

`ShellPermissions.grantStorage(userId)` grants `READ_EXTERNAL_STORAGE` and
`WRITE_EXTERNAL_STORAGE` through `IPackageManager.grantRuntimePermission` to `app.tekit` in the
target user. `ShellAppOps.allowVpn(shellContext, app.tekit, userId)` sets `android:activate_vpn` to
`MODE_ALLOWED`: it reads the package UID for that user through the package service and calls the
hidden `AppOpsManager.setMode` (string or int overload) reflectively on the shell Context's manager.
A refusal is a failure; no `appops` CLI fallback exists. Both primitives require the target user
explicitly; the bootstrap passes only the managed profile.

### Managed Primary and daemon launch

The managed Primary is started with the installer appConfig extra as described above.
`SettingsActivity` applies a valid appConfig only on a fresh install (see [state.md](state.md)).

The daemon command is built by `DaemonLaunch.command(managedSourceDir, managedUserId)`:

```text
/system/bin/env CLASSPATH=<sourceDir> /system/bin/app_process /system/bin \
  --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
```

The source directory must be non-blank and whitespace-free; the user id must be in `1..99999`. The
command is submitted on the engineering-mode page and is not stored under `/sdcard`. The helper
waits for a `pidof tekit-daemon` result within 60 s. The daemon validates the target as a managed
profile of user 0 and attaches to the managed App; the App's manual activation uses the same
`DaemonLaunch` command (`DaemonCommand`) with the installed source directory and the App's own
target user. The manual path writes no script and no attempt mark.

## Profile setup helper

`ProfileSetupMain` is the uid-1000 one-shot helper started from the pushed APK. It accepts
`--result <path>` only: exactly two arguments with the flag once and a non-blank path. A malformed
invocation tries to write the failure to the result path when a `--result` value can be found. The
helper requires `Process.myUid() == 1000`; it uses the system Context, `ProviderClient` and the
main-user `SettingsStore`, and never uses the App session or bridge.

The helper reads the main user's installed package facts itself with
`packageManager.getInstalledPackages(0)`; an empty list fails. It maps each package to
`ProfilePackageFact(name, flags)` and applies the App's packaged package policy:
`ProfileSetupPackages.disallowedPackages` filters to `SystemPackageFilter.FLAG_SYSTEM` packages,
removes the retained 14 and sorts/deduplicates the result. `FLAG_UPDATED_SYSTEM_APP` does not remove
`FLAG_SYSTEM`, so an updated system app stays subject to the filter. The retained 14 are `android`,
`android.auto_generated_rro__`, `android.ext.shared`, `android.ext.services`,
`com.android.providers.settings`, `com.android.packageinstaller`, `com.android.webview`,
`com.android.providers.media`, `com.android.documentsui`, `com.android.externalstorage`,
`com.android.providers.downloads`, `com.android.settings`, `com.android.keychain` and
`com.sprd.engineermode`. The helper takes the package facts directly from the main user's
installed packages; the bootstrap has one shared-storage script and one result file.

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
60 s (500 ms interval) until running, unlocked and initialized. An unreadable initialization flag
does not block a running, unlocked profile. The helper leaves a created profile and marker in place
on failure; it never enables or un-quiets a profile and never replaces an existing marker. It sets
and checks no profile owner. No profile owner is set or queried on adopt either.

`profile.sh` removes the result and status files, writes `profile.started`, launches the helper in
the background and waits up to 120 s, writing `rc=<n> timeout=no` when the helper exits or
`rc=124 timeout=yes` and killing it on timeout. A zero helper exit without a non-empty result is
reported as `rc=1`. On success the result file contains `userId=<id>`; on failure it contains
`error=<single-line reason>`. The bootstrap requires `rc=0 timeout=no` and a valid `userId` in
`1..99999`.

The helper uses `SettingsStore` (main user) for the marker:
`Settings.Global.tekit_managed_profile_user`, written as the decimal user id immediately after
creation and read before the decision. The marker is also read by the daemon's
`managedProfile.delete` and the Companion's automatic activation target. `ProfileDevices` reads
`getProfiles`, checks managed-profile capacity (`canAddMoreManagedProfiles` with
`FEATURE_MANAGED_USERS`), creates with `createProfileForUserEvenWhenDisallowed`, starts with
`startUserInBackground`, reads `isUserRunning`/`isUserUnlocked`, and deletes with
`removeUserEvenWhenDisallowed` for the deletion operation.

## Upgrade notes

- The shared-storage path, the script/status/result formats (`rc=`, `timeout=`, `userId=`,
  `error=`) and the 120 s script/60 s profile-ready waits are a contract between the device helper,
  the engineering-mode automation, the profile helper and the host installer. A format change
  requires all of them in one release.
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
- The bootstrap installs one base APK with the shell uid (2000) and package-installer name into the
  managed user; the daemon's framework install primitive accepts base plus splits with uid 1000 and
  the same package-installer name. Both rely on `install_whitelist` and the session installer
  identity. The bootstrap ensures `app.tekit`'s whitelist entry; `companion.remove` removes it as the
  main-side destruction and a later install/update re-ensures it through the install primitive.
- `android:activate_vpn` is granted through AppOps for the managed user; the App obtains
  `VpnService.prepare` consent itself. The bootstrap does not grant or bypass consent and configures
  no main-user AppOp or accessibility component.
- The appConfig extra is opaque to the bootstrap and installer, Base64-encoded by the helper, and
  validated/applied only by the Primary's `ProductRuntime.applyInstallerConfig` on a fresh record.
  The payload limit is 64 KiB before Base64.
- The helper sets no profile owner, does not query one, and does not send an MDM refresh for the
  profile. A new profile lifecycle step belongs in `ProfileSetup`/`ProfileSetupMain` and its scripts.
- The profile helper runs from the pushed APK, not from an installed main-user App; it reads the
  main user's system-package facts itself through the packaged `SystemPackageFilter` policy.

## Code paths

| Path | Role |
| --- | --- |
| `adb/.../BootstrapMain.kt` | Entry, ordered managed-only bootstrap, appConfig, channel writes |
| `adb/.../BootstrapScripts.kt` | Channel paths, profile script/command, status parsing |
| `adb/.../ShellInstaller.kt` | Shell-owned single-base PackageInstaller session |
| `adb/.../ShellSettings.kt`, `ShellAppOps.kt`, `ShellPermissions.kt`, `ShellCommands.kt`, `ShellContext.kt` | Settings, AppOps, permissions, CLI, Contexts with explicit target user |
| `daemon/.../ProfileSetupMain.kt`, `profile/ProfileSetup*.kt`, `profile/ProfileDevices.kt`, `profile/SystemPackageFilter.kt` | Profile helper, rules, package policy and markers |
| `protocol/.../DaemonLaunch.kt` | Direct daemon command and `LOG_BUFFER_PATH` |
| `boot/installer/*` | Host installer phases and managed-only verification (see `boot/README.md`) |
