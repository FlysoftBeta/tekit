# installation

Implementation contract for managed package install and uninstall, the main-user store, managed-app
state, and installation-level self update. Package-installer/provider constraints are in
[`primitives/03-install.md`](../primitives/03-install.md); wire DTOs in [protocol.md](protocol.md);
catalogue details in [mdm.md](mdm.md); the two removal operations in [removal.md](removal.md).

Device-only verification boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`ManagedApps.kt`](../../app/src/main/kotlin/app/tekit/ManagedApps.kt),
[`InstallPackage.kt`](../../app/src/main/kotlin/app/tekit/InstallPackage.kt),
[`PackageOperations.kt`](../../app/src/main/kotlin/app/tekit/PackageOperations.kt),
[`SystemApps.kt`](../../app/src/main/kotlin/app/tekit/SystemApps.kt),
[`SelfUpdate.kt`](../../app/src/main/kotlin/app/tekit/SelfUpdate.kt),
[`UpdatePackage.kt`](../../app/src/main/kotlin/app/tekit/UpdatePackage.kt),
[`DaemonStreams.kt`](../../app/src/main/kotlin/app/tekit/DaemonStreams.kt),
[`daemon/.../install/FrameworkInstall.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/FrameworkInstall.kt),
[`daemon/.../install/InstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt),
[`daemon/.../install/UninstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt),
[`daemon/.../system/Installer.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/system/Installer.kt),
[`daemon/.../system/Packages.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/system/Packages.kt),
[`daemon/.../update/UpdateHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt),
[`daemon/.../update/UpdateFlow.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt).

The first-install bootstrap is a separate shell path: it ensures `app.tekit` in the install whitelist,
installs the single pushed base APK into the managed user with a shell-owned session, runs the
profile helper from the pushed APK with the App's packaged package policy, and starts the managed
Primary and daemon. The host verifies the managed profile and its marker, the managed App and the
daemon process; it verifies no main placement. The bootstrap installs no main Companion and no
main-user configuration; those belong to `companion.setup`. The managed placement receives the
storage grant and VPN AppOp; the main Companion has no storage grant and no current shared-storage
consumer. See [bootstrap-helper.md](bootstrap-helper.md).

## Managed package install: App side

`InstallPackages.prepare(context, uri)` opens an APK, APKS, APKM or XAPK in place. A `file:` URI is
read by path; another URI opens a seekable descriptor and is read through `/proc/self/fd/<n>`; a
non-seekable source is refused. A plain APK has `AndroidManifest.xml` at the zip root; a bundle is
inspected for APK entries (bundletool `splits/` and `asset-slices/` variants narrow to the first
variant), OBB entries and an icon. The base APK is the one whose manifest has no `split`; split
entries become named streams. `SplitSelection.plan` computes the default split set from ABIs,
device density and installed splits. `PreparedInstall` keeps `StreamedFile` readers (each carries
the MD5/size inspected at prepare time) and a split map; the caller closes it once.

`ManagedApps.inspectForInstall` reads the base APK's package name, version code/name, signer MD5,
file MD5 and size and label; it rejects `app.tekit`, a non-positive version code and a missing
signature as `BAD_REQUEST`. The App's `InstallActivity` (or the system file handler) passes the
opened package to `ProductRuntime.installPackage(prepared, selected)`, which runs the sequence below
and publishes `lastInstallMessage`.

`ManagedApps.install` under `PackageOperations.withLock`:

1. Build the catalogue row from the base APK (`appId = 0`, `name = label`, `iconUrl = null`,
   `downloadUrl = ""`, `type = 0`, `size`, version, signature, MD5, `rating = 0`).
2. Choose the selected split streams, base first.
3. Persist `mdmScope += packageName` and an `InstallClaim(packageName, versionCode, now)`; add the
   package to `PendingInstalls`; refresh the VPN config snapshot.
4. Run `installCatalogueRow`: `mdm.rowWrite` the row → stream the selected APKs through reliable
   pipes to `mdm.install` (`files` in the same order, `timeoutMs`) → when the result reports a
   different installed version, `mdm.rowWrite` the corrected row. The corrected row keeps the name
   and other target fields and replaces version code/name.
5. On success, add the package to `managedApps`, drop the claim, remove it from `PendingInstalls`,
   refresh the VPN config, then write OBB files. An OBB write failure after the package is installed
   throws `InstallPackageException` and does not undo the install.
6. On failure: a failed row write drops the claim; a failed install keeps it when the error
   `mayHaveExecuted`, otherwise drops it; a failed post-install row correction keeps it. `mdmScope`
   stays in every case because the row was written. On a dropped claim, `PendingInstalls` is removed
   and the VPN config refreshed. A non-RPC failure is wrapped as `BAD_REQUEST`.
7. The caller keeps and closes `PreparedInstall`; the App's RPC deadline is the daemon install
   timeout plus 30 s (`installRpcTimeout`).

`PendingInstalls` is process-local and unpersisted; it is read by the VPN config to hide pending
packages. The persisted `installClaims` have no automatic settlement pass: a claim is cleared by the
App's later managed-app operations, not by a reconcile or startup sweep. `mdmScope` is the set of
packages tekit has written a row for; it is not removed on install failure.

The daemon's `mdm.install` validation and sequence:

- requires an attached primary session and the main-scope installer/package wrappers;
- rejects `app.tekit` (naming `update.install` and `companion.setup`), a blank package, a
  non-positive version code, no descriptor or more than 64, a count mismatch, a negative file size,
  a non-lowercase-32-hex MD5, or a non-positive timeout;
- requires a catalogue row for the package with exactly the requested version;
- runs the framework install primitive: validate the request, ensure the package's main-user
  `install_whitelist` entry, then `Installer.installFromFds(files, expected,
  InstallMetadata(package, version), timeout)` for one base-plus-splits session;
- sends the explicit MDM catalogue refresh after the session (`MdmInstallOperation`);
- reads the installed package from the main package service and returns
  `MdmInstalled(packageName, versionCode, versionName)` (version name fallback is the code).

`FrameworkInstall` writes no MDM row and sends no refresh. Its `ensureWhitelist` step validates the
request and adds the package to the whitelist without opening a session; `install` adds the session.
The install request checks are shared with `Installer` through `requireInstallRequest`.

`Installer.installFromFds` creates one `PackageInstaller` session with `MODE_FULL_INSTALL`, the App
package name, size equal to the sum of expected sizes, `INSTALL_REPLACE_EXISTING` and
`INSTALL_ALLOW_DOWNGRADE` set reflectively, installer name `com.android.packageinstaller` and the
wrapper's user. It opens the session, wraps the raw `IPackageInstallerSession` in the public
`PackageInstaller.Session`, writes each descriptor as `base.apk` then `splitN.apk`, and verifies:

- read bytes do not exceed a positive expected size;
- the pipe reports no writer error (`fd.checkError()`);
- the byte count equals a positive expected size;
- the MD5 equals the expected lowercase hex;
- `fsync` then commit with a local one-shot `IIntentSender`.

A write or commit failure abandons the session. Commit results: `STATUS_SUCCESS` is success;
`STATUS_PENDING_USER_ACTION` is `PERMISSION_DENIED` (check the whitelist/installer); other statuses
are `INTERNAL`. After a successful commit, `confirmInstalled` polls the package service for up to
15 s until the reported version code is at least the target; a timeout is `INTERNAL`. The caller
owns and closes the descriptors; the installer reads through a duplicate.

The main install whitelist is `Settings.Global.install_whitelist` in the `;a;b;` shape. The bootstrap
ensures `app.tekit` in it; the framework install primitive ensures the package's entry for every
install or update, including `mdm.install`, `update.install` and the `companion.setup` main install.
`mdm.uninstall` removes the package's entry before uninstalling; `companion.remove` removes
`app.tekit`'s entry as the main-side destruction; a later install or update re-ensures it through
the primitive. The session names `com.android.packageinstaller` as its installer; without the
whitelist entry and that installer name the OEM path reports `STATUS_PENDING_USER_ACTION`. The
bootstrap grants the managed placement's storage permissions and `android:activate_vpn` AppOp
separately ([bootstrap-helper.md](bootstrap-helper.md)).

## Uninstall

`ManagedApps.uninstall(runtime, packageName)` under `PackageOperations.withLock`:

1. require a non-blank package name;
2. call `mdm.uninstall`; `NOT_FOUND` is ignored because the package is already absent;
3. call `mdm.rowDelete` for the package;
4. only after that call, remove the package from `managedApps`, `mdmScope` and `installClaims`, remove
   it from `PendingInstalls`, and refresh the VPN config.

A failed row delete keeps the package in `mdmScope` so a retry removes the row; the local state is
cleared only after the row delete succeeds. `mdm.uninstall` rejects `app.tekit` (self update and
`companion.remove` own it), requires a primary session and the main installer, and runs the
uninstall composition: remove the package from the main-user `install_whitelist` entry, call
`Packages.uninstall`, then send the explicit MDM catalogue refresh (`UninstallOperation`). A failed
uninstall does not send the refresh. `Packages.uninstall` checks whether the package is installed
first; an absent package is success. It calls `deletePackageVersioned(package,
VERSION_CODE_HIGHEST)` with a local `IPackageDeleteObserver2` and the wrapper's user, waits up to
60 s, and maps: success → done; user action required → `PERMISSION_DENIED`; internal failure while
the package is absent → done; other failures → `INTERNAL`. `mdm.uninstall` never changes the
catalogue row; the upper managed-app operation removes the row with `mdm.rowDelete`.

## System-app store

`SystemApps` is the catalogue tab, disjoint from managed apps: `systemAppsOf` excludes `app.tekit` and
every package in `managedApps` or `mdmScope`. The status classification is
`INSTALLED`/`UPDATE_AVAILABLE`/`NOT_INSTALLED`/`VERSION_AHEAD`/`INVALID` from
`SystemAppStatus`; a row is usable when version > 0, size >= 0, MD5 and signature are 32 lowercase
hex, and `downloadUrl` is HTTPS with a host.

`SystemApps.install(runtime, app)` requires the package to be not managed, accepts only
`NOT_INSTALLED` or `UPDATE_AVAILABLE`, and under `PackageOperations.withLock` runs
`installCatalogueRow`: write the row, stream the APK downloaded from the row into `mdm.install`, and
write the corrected row when needed. The download is read while being piped: the stream's MD5, package
name, version code, signing certificate and size must match the row, otherwise the pipe closes with
an error and the daemon abandons the session. No file is written; no `managedApps`, `mdmScope`,
`installClaims`, `alwaysRunApps` or `PendingInstalls` entry is written. Its uninstall calls
`mdm.uninstall` only (whitelist removal, package uninstall and refresh) and leaves the row.

## Managed-app cleanup

There is no aggregate "clean up managed apps" RPC. Cleanup facts:

- `mdm.uninstall` removes one main-user package; `mdm.rowDelete` removes one catalogue package row;
  `ManagedApps.uninstall` performs both and then clears the package from the App's managed state.
- There is no daemon reconcile sweep: rows outside the packages the App explicitly writes stay
  untouched, and a managed package without a row stays reported by `mdm.apps`, not rebuilt.
- `companion.remove` removes only the main-user Companion, its self row/whitelist and the main-user
  settings/policy rows; managed apps and their catalogue rows stay. `managedProfile.delete` removes
  the managed profile (and the managed App/settings with it); the main-user Companion and its row are
  not touched. See [removal.md](removal.md).
- The App's managed state is persisted in `managedApps`, `mdmScope` and `installClaims`; the
  application-list keep set is those lists. `PendingInstalls` is the only process-local addition.
- `managedApps` and `mdmScope` can be removed package-by-package by `ManagedApps.uninstall`; a
  profile deletion removes the managed App by removing its profile.

## Self update (installation level)

Self update is the `update.install` operation; it updates the placements that exist from one APK
stream and restarts the daemon from the managed installed path. The managed App is always installed
or updated; the main Companion is updated only when it is installed at call start. The App-side
preparation and the daemon-side sequence are:

### App preparation

- The candidate file is a whole `tekit-<versionName>-<versionCode>.tar.zst` or its first volume
  (`*.tar.zst.00`). `UpdatePackage.readApk` reads only the entry `tekit/update/tekit.apk`, streaming it
  through zstd (continuous mode) and tar; it rejects unsafe entry names, a missing/duplicate/empty
  entry, an entry above 512 MiB, and a volume selected out of order. A split stream asks
  `nextVolume(n)` (1-based; 2 is `.01`) for the user-picked file; no sibling file is opened and
  nothing is written to disk. The package is read twice: once to inspect, once to stream to the
  daemon.
- `SelfUpdate.installPackage` serializes updates with a mutex. It reads the APK manifest/signature
  through `ApkStream`, rejects a split APK, missing version code/signature, a package other than
  `app.tekit`, a version lower than the installed managed App, or a different signer (`SelfUpdatePolicy`).
- It persists `UpdateState(phase = INSTALLING, targetVersionCode, targetMd5, startedAt)` before the
  binder call, streams the APK through one reliable pipe to `callWithFile(update.install)`, and
  persists `INSTALLED` on the success reply. A definite `RpcException` or any non-RPC exception
  marks `FAILED`; a cancellation or an `RpcException` whose code may have executed keeps `INSTALLING`
  for recovery. The RPC deadline is `DEFAULT_TIMEOUT_MS × 2` (2 × 600 s) plus a reply grace.
- `UpdateRecovery.settle` runs on the Primary start, every daemon attach, and after the grace
  deadline: `INSTALLING` becomes `COMPLETE` when the installed managed version reaches the target,
  or `FAILED` when `startedAt + TOTAL_TIMEOUT_MS + 60 s` has passed; `INSTALLED` becomes `COMPLETE`;
  a later installed version turns `FAILED` back to `COMPLETE`. The installed managed version is the
  only success proof.
- The update leaves `AppState.companionSetupIntent` unchanged and creates no main Companion. There
  is no package-replaced product receiver; an update is a user-selected package.

### Daemon sequence

`UpdateHandlers.install` captures every service at call start (primary session; target installer and
packages; main installer and packages; catalogue; main settings; system Context; current companion
session), so replacing either App cannot null them. It validates `UpdateInstallParams`:

- package must be `app.tekit`;
- version code positive; signature hex; MD5 32 lowercase hex; size positive; timeout positive;
- exactly one descriptor.

The handler then refuses when the main App's process is persistent (`providers.isPersistent`; the
process would survive the install and the system would restart it from the replaced APK), reads the
installed managed App and the installed main Companion (`NOT_FOUND` means the main placement is
absent; other read failures propagate), and builds the target self row from the request metadata
with a borrowed display identity only when the main Companion is installed. A preflight refusal
writes nothing.

`UpdateFlow.run` first runs `UpdateChecks.requireReplacement` for the installed managed App and,
when present, the installed main Companion: the request signer must match each installed placement
and the request version must be at least each installed version. The target version is therefore at
least the maximum of the installed placements' versions, so a retry after a partial update cannot
downgrade a placement that reached a higher version. This preflight writes nothing.

With the main Companion installed:

1. upsert the target main Companion row;
2. install the main Companion from the request stream through the framework install primitive
   (validate, main-user install whitelist, one PackageInstaller session in the main user) with the
   request MD5/size and target version; the stream is consumed here only;
3. read the main installed package and require its signer/version to match the target and its source
   directory; rewrite the row to the version PackageManager reports and upsert it; a readback/record
   failure records `lastError` and rethrows;
4. send the explicit MDM catalogue refresh;
5. install the managed App from the main Companion's installed source directory: open the main
   `sourceDir` APK, install it in the target user through the same primitive with the request
   MD5/size and target version, and close the opened descriptor;
6. read the managed installed package and require its signer/version/source directory;
7. schedule a daemon restart from the managed installed `sourceDir` and return
   `UpdateStatus(INSTALLED, targetVersionCode)`.

With the main Companion absent:

1. install the managed App from the request stream through the framework install primitive
   (validate, install whitelist, one PackageInstaller session in the target user) with the request
   MD5/size and target version;
2. send the explicit MDM catalogue refresh;
3. read the managed installed package and require its signer/version/source directory;
4. schedule a daemon restart from the managed installed `sourceDir` and return
   `UpdateStatus(INSTALLED, targetVersionCode)`.

The main-absent branch writes no main self row, starts no main install, reads no main placement and
enters no main recovery path. Both branches ensure the `app.tekit` installation whitelist through the
primitive and restart the daemon from the managed installed path.

Failure handling:

- A failure while the target row was written and the main install was attempted restores the main
  Companion's self row when the main session attached at call start is still the current one
  (`SelfRegistration.assert`); otherwise the target row stays and `lastError` records that the main
  session changed/ended or was absent. The original failure is rethrown.
- A failure while reading or recording the installed main Companion records `lastError` and
  rethrows; no managed install or restart starts. The main row is at the target or the rewritten
  installed version depending on the step that failed.
- A failure after the main install attempt reads the managed installed package and records the main
  version, target row, managed version and whether the managed session remains attached. If the
  managed readback proves the target build (version >= target, same signer, source directory
  present), it schedules a restart from that source directory. The main-absent branch records only
  the managed readback and session state and never reads, restores or installs the main placement.
  The App's `UpdateRecovery` settles the record.

The daemon handler never closes the request descriptor; `DaemonServer` closes it after the handler.
The restart is scheduled 500 ms after the reply (`scheduleRestartFrom`); a failed restart keeps the
current instance serving and records `lastError`.

`update.install` is installation-level and updates only the placements that exist. It is exclusive;
the App marks `INSTALLING` before the call and keeps it open for a possibly executed failure. The
daemon restart uses the managed installed path and the same target user (see [daemon.md](daemon.md)).

## Upgrade notes

- A managed install request is one `mdm.install` with one descriptor per APK in base-then-splits
  order. The descriptor MD5/size are verified by the daemon before commit; the App's `InstallFile`
  list must match the descriptor order and count.
- The catalogue row is a precondition and a separate write. Installing never writes/deletes rows;
  uninstalling never changes rows; `ManagedApps` persists the claim and scope before writing the row.
  A failed install keeps `mdmScope`; a failed row delete keeps the scope entry.
- The install session installer name `com.android.packageinstaller`, the `install_whitelist` entry
  and the session's target user are the OEM silent-install path. A new installer package or whitelist
  key needs the bootstrap, daemon and package-installer caller updated together.
- The framework install primitive (`FrameworkInstall`) owns the install-whitelist entry and one
  PackageInstaller session (base plus splits); it writes no MDM row and sends no refresh. `mdm.install`,
  `update.install` and `companion.setup` compose it with their explicit refresh; `mdm.uninstall`
  removes the whitelist entry, uninstalls and refreshes; the bootstrap's shell install is a single
  base APK without the primitive.
- `update.install` consumes its single request stream once: the main install when the main Companion
  is installed, or the managed install when it is absent. With the main Companion present, the
  managed App is installed from the main Companion's installed APK. A new update step that re-reads
  the request pipe or installs the managed App from a second file changes the stream contract.
- `update.install` refuses a persistent App process before writing anything; a persistent process
  must be rebuilt or the device restarted before updating.
- The update target version is at least the maximum of the installed managed App and, when present,
  installed main Companion versions; the request signer must match each installed placement. A
  main-absent update writes no main self row and creates no main Companion; a later `companion.setup`
  is the only creator of a missing main Companion.
- Update success is proven by the managed installed version, not by a reply; `UpdateState` is the
  crash-recovery record. A new update phase must be added to `UpdatePhase`, the App's recovery policy
  and the daemon result contract together.
- The release package entry is `tekit/update/tekit.apk`; the volume naming and reassembly are part
  of `UpdatePackage` and the release package (see [release.md](release.md)).
- `installClaims` have no automatic settlement loop; adding one needs an explicit App start/attach
  trigger and a decision on open claims.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../ManagedApps.kt` | Managed install/uninstall state, claims, row/install sequence |
| `app/.../InstallPackage.kt`, `SplitSelection.kt` | Package formats, splits, OBB |
| `app/.../PackageOperations.kt` | Install/uninstall serialization |
| `app/.../SystemApps.kt`, `SystemAppStatus.kt` | System-app store tab and validation |
| `app/.../DaemonStreams.kt` | Reliable pipes |
| `app/.../SelfUpdate.kt`, `UpdatePackage.kt`, `UpdateRecovery` | Self update client and recovery |
| `daemon/.../install/FrameworkInstall.kt` | Validate + whitelist + PackageInstaller session primitive |
| `daemon/.../install/InstallHandlers.kt`, `UninstallHandlers.kt` | `mdm.install` (primitive + refresh), `mdm.uninstall` (whitelist + uninstall + refresh) |
| `daemon/.../system/Installer.kt`, `Packages.kt` | PackageInstaller session and package service |
| `daemon/.../update/UpdateHandlers.kt`, `UpdateFlow.kt` | Existing-placement update, row and restart |
| `daemon/.../system/SettingsStore.kt` | Whitelist list helpers |
