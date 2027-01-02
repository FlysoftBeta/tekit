# tekit bootstrap and Companion

First install of tekit without root: the host installer pushes the signed App APK and, when
configured, the opaque installer `appConfig`, runs the shell-side `BootstrapMain` helper, and the
helper writes tekit's self MDM row through the vendor engineering mode before installing the App.
After the Main installation exists, `BootstrapMain` creates the Managed Profile and makes the
installed APK available there with `IPackageManager.installExistingPackageAsUser`.

There is no host or adb hydrate command. After dehydrate, Main is hidden in user 0 while its
Companion remains visible in the Managed Profile. The user opens Companion; it connects to the
running daemon or guides a manual engineering-mode start, supplies its AppSession, and requests
hydration. Main and Companion use the same APK.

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

The config fields, the timeout and phase tables and the CLI failure report are in
[`boot/README.md`](../boot/README.md#installer). What the phases rely on:

- `unlock` requires `RUNNING_UNLOCKED` and a dismissed lock screen, and is checked again right
  before `bootstrap`, because the helper drives the screen.
- `push` places the APK at `/data/local/tmp/tekit-install.apk` and, with `appConfig`, its exact JSON
  text at `/data/local/tmp/tekit-installer-app-config.json`; both are removed after the bootstrap,
  also when it fails.
- `bootstrap` runs the device helper below.
- `install` finds the base APK for Android user 0, verifies that its SHA-256 matches the host APK
  and reads package metadata.
- `daemon` separately observes whether the daemon process exists.

The vendor `Adb shell` page is a command launcher, not a shell: it splits arguments on whitespace,
does not expand variables, treats `;` literally and shows output in a `Command result:` area.
Row registration writes a real shell script under `/sdcard/tekit` and submits only
`/system/bin/sh <script>`; the script records its result in a status file. The daemon replacement
submits its `app_process` command directly and observes the daemon PID set. The page is driven by
`UiAutomation` in the bootstrap helper.

## Device helper

[`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) runs as uid 2000 and takes
`<apk> [--app-config <path>]`; the APK falls back to `java.class.path`. It performs these steps in
order:

1. Parse the arguments, read the appConfig file when given, and resolve the APK path.
2. Read the APK facts with the shell `PackageManager`; a package other than `app.tekit` aborts.
3. Open the engineering mode, write `/sdcard/tekit/row.sh`, run it as uid 1000 and wait for the
   row marker. The script upserts tekit's MDM self `APP_INFO` row and checks it is present.
4. Merge `app.tekit` into `Settings.Global.install_whitelist` as `com.android.shell`; existing
   entries are preserved.
5. Install the pushed APK for user 0 with a shell-owned PackageInstaller session and grant its
   storage permissions. On the Android 9 CB-C8-STU, bootstrap also uses SPRD's `power_ex` service as
   shell to allowlist `app.tekit` for AutoLaunch, SecondaryLaunch and lock-screen cleanup. It reads
   back the three entries and logs any that need attention. Installation can finish with these
   entries pending, and Main's Status page offers the system Settings guide.
6. Provision the Companion profile through the Android framework and Binder APIs.
7. Submit `/system/bin/app_process -cp <apk> /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace`
   as uid 1000 through engineering mode and wait until the previous daemon PID is gone and a
   replacement is running. This is the installer's explicit replace path; it never compares
   versions.
8. Allow `android:activate_vpn`, enable the Main accessibility component in user 0's secure
   settings, start `app.tekit/.SettingsActivity` with the Base64 appConfig extra when one was
   passed, verify
   `app.tekit` in user 0, delete the pushed APK under `/data/local/tmp`, and exit 0.

The helper never opens the OEM MDM provider directly, never uses root, and keeps no deployment
state. The row script and its logs and markers stay under `/sdcard/tekit` for diagnostics.

## Companion profile

The App has one APK and two App roles. `MAIN` is the user-0 installation with the normal product
runtime. `COMPANION` is the installation in tekit's Managed Profile. Role is derived from the
Android user, not stored in preferences. Each Android component checks the role at entry; Main-only
components do nothing in Companion and the Companion Activity does nothing in Main.

The shell-owned provisioner uses `CREATE_USERS` to discover and create the profile:

1. Reads the live user records and scopes them to user 0's profile IDs, including disabled profiles.
   It adopts the single managed profile named `tekit companion` after an interrupted run. Multiple
   matching profiles fail the bootstrap. If only a foreign managed profile exists, bootstrap fails.
2. When creating a profile, lists user 0's installed system packages and computes
   `disallowedPackages` with
   [`ManagedProfilePackagePolicy`](../adb/src/main/kotlin/app/tekit/adb/ManagedProfilePackagePolicy.kt).
   The retained allowlist contains the framework, package installer, settings, WebView, media,
   DocumentsUI, external storage, downloads, keychain and engineering mode.
3. Creates the profile with
   `UserManager.createProfileForUserEvenWhenDisallowed`: API 28–29 passes
   `(name, FLAG_MANAGED_PROFILE, 0, disallowedPackages)`; API 30+ passes the managed user type
   `android.os.usertype.profile.MANAGED` before the flags and parent user, matching the framework
   method on that release.
4. Calls hidden `IPackageManager.installExistingPackageAsUser` for `app.tekit` and `<profileId>`
   (the four-argument API 28 form or the five-argument API 29+ form) and verifies the package is
   installed in that user.
5. Starts the Companion user in the background through hidden
   `IActivityManager.startUserInBackground`, so the daemon can connect its provider immediately
   after bootstrap.

A repeated bootstrap is idempotent: it adopts the named profile and retries the existing-package
install. The system package snapshot is used only when creating the
profile; an existing profile is not trimmed again on later runs or system upgrades.

The exported [`CompanionActivity`](../app/src/main/kotlin/app/tekit/CompanionActivity.kt) is the
Companion entry; neither user has a `MAIN`/`LAUNCHER` entry or launcher icon. It has no
accessibility path, VPN, dock, Install, Settings or background startup tracks.

## Companion recovery

Dehydrate hides the Main package and the managed apps only in user 0. The Companion package stays
installed and visible in its managed profile. `app.tekit`'s MDM self row and install-whitelist
entry are removed with the other hidden packages' entries. Hydration recreates the self row from
the installed APK's metadata (the same values the bootstrap self row carries) and adds its
whitelist entry before unhiding Main, so a fresh daemon can restore Main without its in-memory
state. Teardown removes that identity and the whole Companion profile.

Companion handshake uses the existing AppSession and bridge binders. The daemon keeps a Main bridge
to user 0 and a second Companion bridge to the profile user, so Companion can see the daemon and
its hydration state while Main is still running. The daemon records the App role and user ID in
each session; Main-only capabilities and RPCs are gated from the Companion session. Provider
access names the Android user explicitly and uses `getContentProviderExternal` under system app ID
1000.

Companion offers two recovery paths:

- **Daemon present:** the Compose `CompanionActivity` reads `system.hydration`. It shows
  “tekit 正在运行” in `HYDRATED`, “正在恢复…” in `APP_READY`, and “tekit 已暂停” with the
  “恢复 tekit” button in `NOT_HYDRATED`; pressing it sends `system.hydrateMain`. The touch prompt
  is shown in `APP_READY`.
- **Cold daemon:** if no daemon is attached, `CompanionActivity` builds the single command from
  `CompanionCommand.command(sourceDir)` (a thin wrapper over `DaemonCommand.companion`), copies it
  to the primary clip and opens the vendor engineering mode in its own Managed Profile. The command
  is
  `/system/bin/app_process -cp <apk> /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace --jump-engineermode --open-companion`.
  The user pastes it in the managed-profile Adb shell. That process has uid 101000 and app ID 1000;
  `--jump-engineermode` makes it open `com.sprd.engineermode/.EngineerModeActivity` in user 0
  through `IActivityManager.startActivityAsUser` and exit 0, without taking the instance lock,
  creating a bridge or touching state. The clipboard is shared with the main user through
  related-profile clipboard sharing. The user pastes the same command in the main-user engineering
  mode; that process has uid 1000, ignores `--jump-engineermode`, takes the instance with
  `--replace` and starts the daemon. After startup, `--open-companion` opens Companion in its
  managed profile. The page splits the command on whitespace and execs it without a shell, so the
  APK path must contain no whitespace. Both AppBridges then keep retrying:
  Main's attach reply declares `HYDRATED` or `APP_READY`, and a daemon reached by Companion alone
  probes Main's visibility in user 0 for `NOT_HYDRATED` or `APP_READY`. The Activity shows the
  matching action.

Main's automatic activation and Companion's activation button use the daemon instance lock to
confirm absence for three seconds. Companion waits for its bridge when the lock has a holder or
an attach call is in progress. Once a binder arrives, Companion polls `system.hydration` and
retries temporary errors while the session is being published or replaced.

While the daemon is `NOT_HYDRATED`, three short Action Key presses with at most 250 ms between
presses also schedule hydration.

`system.hydrateMain` is the only state-changing RPC allowed from Companion; in `NOT_HYDRATED` it
schedules the daemon's exclusive conversion (in `APP_READY` it is an idempotent success, in
`HYDRATED` unavailable). Before unhiding Main the daemon restores its self registration, whitelist
and MDM refresh, starts the Network Kill Loop (private DNS hostname `127.0.0.1` in hostname mode,
`killUid` on mdmservice's uid with a 100 ms delay), unhides Main, reconciles the VPN settings
synchronously, stops the loop and returns private DNS to `opportunistic` with no manual hostname,
then publishes `APP_READY` and requests a Main bridge reattach. The provider can start Main in the
background. On Android 9 the daemon retries starting Main's `HydrationActivity` in user 0 for five
seconds while Main is unattached. That Activity shows a full-screen 10% gray overlay to keep Main
in the foreground until hydration completes, then finishes. A failed first launch shows a
“请触摸屏幕” toast. If Main is still unattached, the daemon opens Companion with the same prompt
and retries for five more seconds. Exhausting the windows leaves the daemon `APP_READY`; it does
not run dehydrate cleanup. A failed restore leaves it `NOT_HYDRATED`, retryable. Main's
`ProductRuntime` then restores managed packages, completes hydration, and opens Dock. Companion
keeps its read-only hydration view while Main is active.

The daemon uses the package binder supplied by Companion, with target user 0 explicitly.
The installer writes `install_whitelist` through the shell helper.

## Failure modes

- **The row script does not run:** the bootstrap fails with the helper status and script
  log tail. The engineering mode must be reachable and the device unlocked.
- **Companion provisioning fails:** read the host installer's bootstrap error. An
  `installExistingPackageAsUser` or package-verification failure leaves the named profile available
  for the next bootstrap to adopt.
- **Install session needs user action:** check `install_whitelist` and the session installer, then
  rerun the bootstrap. A row present with the package missing is the safe intermediate.
- **Companion cannot find a warm daemon:** paste the exact command shown by the Companion Activity
  in the managed-profile engineering mode, then the same command in the main-user engineering
  mode. The managed-profile process opens the main-user page; the main-user process starts the
  daemon with `--replace`.
- **Recovery starts but Main does not connect:** keep Companion open; read the daemon hydration
  status and the `tekit-daemon` logcat lines. A new hydrate request schedules the conversion again
  on the same daemon and does not hide anything again.
- **Teardown cannot remove the profile:** the daemon reports the failed self-removal step and does
  not uninstall Main. Retry after resolving the user/profile state.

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
