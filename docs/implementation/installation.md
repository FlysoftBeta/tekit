# installation

Implementation contract for managed package install and uninstall, the main-user store, managed-app
state, and installation-level self update. Package-installer/provider constraints are in
[`primitives/03-install.md`](../primitives/03-install.md); wire DTOs in [protocol.md](protocol.md);
catalogue details in [mdm.md](mdm.md); the two removal operations in [removal.md](removal.md).

Device-only verification boundaries are in
[`architecture/limits.md`](../architecture/limits.md).

Code: [`ManagedApps.kt`](../../app/src/main/kotlin/app/tekit/ManagedApps.kt),
[`InstallPackage.kt`](../../app/src/main/kotlin/app/tekit/InstallPackage.kt),
[`PackageOperations.kt`](../../app/src/main/kotlin/app/tekit/PackageOperations.kt),
[`SystemApps.kt`](../../app/src/main/kotlin/app/tekit/SystemApps.kt),
[`SelfUpdate.kt`](../../app/src/main/kotlin/app/tekit/SelfUpdate.kt),
[`UpdatePackage.kt`](../../app/src/main/kotlin/app/tekit/UpdatePackage.kt),
[`DaemonStreams.kt`](../../app/src/main/kotlin/app/tekit/DaemonStreams.kt),
[`daemon/.../install/InstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt),
[`daemon/.../install/UninstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt),
[`daemon/.../system/Installer.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/system/Installer.kt),
[`daemon/.../system/Packages.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/system/Packages.kt),
[`daemon/.../update/UpdateHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt),
[`daemon/.../update/UpdateFlow.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt).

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
packages. `InstallClaimSettlement` is a pure policy for later claim reconciliation (installed version
proves success, a missing package stays open until `CLAIM_TTL_MS` 10 min, a failed query stays open);
no current call site invokes it. `mdmScope` is the set of packages tekit has written a row for and is
the scope passed to `mdm.reconcile`; it is not removed on install failure.

The daemon's `mdm.install` validation and sequence:

- requires an attached primary session and the main-scope installer/package wrappers;
- rejects `app.tekit` (`update.install` owns it), a blank package, a non-positive version code,
  no descriptor or more than 64, a count mismatch, a negative file size, a non-lowercase-32-hex MD5,
  or a non-positive timeout;
- requires a catalogue row for the package with exactly the requested version;
- adds the package to the main-user install whitelist and sends the MDM refresh;
- calls `Installer.installFromFds(files, expected, InstallMetadata(package, version), timeout)` and
  reads the installed package from the main package service;
- returns `MdmInstalled(packageName, versionCode, versionName)` (version name fallback is the code).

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
helper adds `app.tekit` to it; the daemon adds each managed package before its install (`mdm.install`)
and update targets (`update.install`). The session names `com.android.packageinstaller` as its
installer; without the whitelist entry and that installer name the OEM path reports
`STATUS_PENDING_USER_ACTION`. The bootstrap grants the storage permissions and `android:activate_vpn`
AppOp separately ([bootstrap-helper.md](bootstrap-helper.md)).

## Uninstall

`ManagedApps.uninstall(runtime, packageName)` under `PackageOperations.withLock`:

1. require a non-blank package name;
2. call `mdm.uninstall`; `NOT_FOUND` is ignored because the package is already absent;
3. call `mdm.rowDelete` for the package;
4. only after that call, remove the package from `managedApps`, `mdmScope` and `installClaims`, remove
   it from `PendingInstalls`, and refresh the VPN config.

A failed row delete keeps the package in `mdmScope` so a retry removes the row; the local state is
cleared only after the row delete succeeds. `mdm.uninstall` rejects `app.tekit` (self update and
`companion.remove` own it), requires a primary session and the main installer, and calls
`Packages.uninstall`. `Packages.uninstall` checks whether the package is installed first; an absent
package is success. It calls `deletePackageVersioned(package, VERSION_CODE_HIGHEST)` with a local
`IPackageDeleteObserver2` and the wrapper's user, waits up to 60 s, and maps: success → done; user
action required → `PERMISSION_DENIED`; internal failure while the package is absent → done; other
failures → `INTERNAL`. `mdm.uninstall` never changes the catalogue row.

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
`mdm.uninstall` only and leaves the row.

## Managed-app cleanup

There is no aggregate "clean up managed apps" RPC. Cleanup facts:

- `mdm.uninstall` removes one main-user package; `mdm.rowDelete` removes one catalogue package row;
  `ManagedApps.uninstall` performs both and then clears the package from the App's managed state.
- `mdm.reconcile` computes deletion candidates from `scope` minus `managed` minus `app.tekit` and
  deletes rows one at a time; it reports managed packages without rows in `missing` and sends no
  refresh.
- `companion.remove` removes only the main-user Companion, its self row/whitelist and the main-user
  settings/policy rows; managed apps and their catalogue rows stay. `managedProfile.delete` removes
  the managed profile (and the managed App/settings with it); the main-user Companion and its row are
  not touched. See [removal.md](removal.md).
- The App's managed state is persisted in `managedApps`, `mdmScope` and `installClaims`; the
  application-list keep set is those lists. `PendingInstalls` is the only process-local addition.
- `managedApps` and `mdmScope` can be removed package-by-package by `ManagedApps.uninstall`; a
  profile deletion removes the managed App by removing its profile.

## Self update (installation level)

Self update is the `update.install` operation; it replaces `app.tekit` in the main user and the managed
user from one APK stream and restarts the daemon. The App-side preparation and the daemon-side
sequence are:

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

### Daemon sequence

`UpdateHandlers.install` captures every service at call start (primary session; target installer and
packages; main installer and packages; catalogue; main settings; system Context; current companion
session), so replacing either App cannot null them. It validates `UpdateInstallParams`:

- package must be `app.tekit`;
- version code positive; signature hex; MD5 32 lowercase hex; size positive; timeout positive;
- exactly one descriptor.

The preflight order is: capture services, validate the request, refuse when the main App's process is
persistent (`providers.isPersistent`; the process would survive the install and the system would
restart it from the replaced APK), then run `UpdateChecks.requireReplacement` (the request's signature
matches the installed managed App's signer and the request version is not lower than the installed
managed version), and build the target self row from the request metadata with a borrowed display
identity. A preflight refusal writes nothing.

`UpdateFlow.run`:

1. upsert the target main Companion row;
2. add `app.tekit` to the main-user install whitelist and send the MDM refresh;
3. install the main Companion from the request stream: the main installer takes the single request
   descriptor with the request MD5/size and target version; the stream is consumed here only;
4. read the main installed package and require its signer and version to match the target; rewrite
   the row to the version PackageManager reports and upsert it; a readback/record failure records
   `lastError` and rethrows;
5. install the managed App from the main Companion's installed source directory: open the main
   `sourceDir` APK, install it in the target user with the request MD5/size and target version, and
   close the opened descriptor;
6. read the managed installed package and require its signer/version/source directory;
7. schedule a daemon restart from the managed installed `sourceDir` and return
   `UpdateStatus(INSTALLED, targetVersionCode)`.

Failure handling:

- A failure in the first block (row upsert, whitelist, refresh, or the main install) restores the main
  Companion's self row when the main row was written and the companion session attached at start is
  the current one (`SelfRegistration.assert`); otherwise the target row stays and `lastError` records
  that the main session changed/ended or was absent. The original failure is rethrown.
- A failure while reading or recording the installed main Companion records `lastError` and
  rethrows; no managed install or restart starts. The main row is at the target or the rewritten
  installed version depending on the step that failed.
- A failure after the managed install attempt reads the managed installed package and records
  `lastError`. If the managed readback proves the target build (version >= target, same signer,
  source directory present), it schedules a restart from that source directory; otherwise it records
  the main version, target row, managed version and whether the managed session remains attached.
  The App's `UpdateRecovery` settles the record.

The daemon handler never closes the request descriptor; `DaemonServer` closes it after the handler.
The restart is scheduled 500 ms after the reply (`scheduleRestartFrom`); a failed restart keeps the
current instance serving and records `lastError`.

`update.install` is installation-level and acts on both users in one call. It is exclusive; the App
marks `INSTALLING` before the call and keeps it open for a possibly executed failure. The daemon
restart uses the managed installed path and the same target user (see [daemon.md](daemon.md)).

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
- `update.install` consumes its single request stream once (main install) and installs the managed App
  from the main Companion's installed APK. A new update step that re-reads the request pipe or
  installs the managed App from a second file changes the stream contract.
- `update.install` refuses a persistent App process before writing anything; a persistent process
  must be rebuilt or the device restarted before updating.
- Update success is proven by the managed installed version, not by a reply; `UpdateState` is the
  crash-recovery record. A new update phase must be added to `UpdatePhase`, the App's recovery policy
  and the daemon result contract together.
- The release package entry is `tekit/update/tekit.apk`; the volume naming and reassembly are part
  of `UpdatePackage` and the release package (see [release.md](release.md)).
- `InstallClaimSettlement` is a policy with no caller; adding a claim settlement pass needs an
  explicit App start/attach trigger and a decision on open claims.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../ManagedApps.kt` | Managed install/uninstall state, claims, row/install sequence |
| `app/.../InstallPackage.kt`, `SplitSelection.kt` | Package formats, splits, OBB |
| `app/.../PackageOperations.kt` | Install/uninstall serialization |
| `app/.../SystemApps.kt`, `SystemAppStatus.kt` | System-app store tab and validation |
| `app/.../DaemonStreams.kt` | Reliable pipes |
| `app/.../SelfUpdate.kt`, `UpdatePackage.kt`, `UpdateRecovery` | Self update client and recovery |
| `daemon/.../install/InstallHandlers.kt`, `UninstallHandlers.kt` | `mdm.install`, `mdm.uninstall` |
| `daemon/.../system/Installer.kt`, `Packages.kt` | PackageInstaller session and package service |
| `daemon/.../update/UpdateHandlers.kt`, `UpdateFlow.kt` | Two-user update and restart |
| `daemon/.../system/SettingsStore.kt` | Whitelist list helpers |
