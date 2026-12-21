# Package installation, removal and updates

<a id="安装卸载与更新"></a>

Primary installs ordinary apps in the Managed Profile through Android. For Main User, Primary records catalogue scope and sends catalogue and package requests to Daemon. The OEM catalogue records the target version, each user's package manager reports the installed version, and Android can share the package version across users. The same package name can have a different installation status in each user.

Bootstrap handles first deployment. It installs one base APK in the Managed Profile selected by the work profile pointer and waits for Primary's startup receipt. Companion setup, Companion removal and Managed Profile deletion each have their own entry points. [Bootstrap](bootstrap-helper.md) · [Companion setup](app.md#daemon-握手与-companion-设置) · [Removal](removal.md)

<a id="导入软件包"></a>

## Import an app package

Both file install windows run in Primary. The [entry Activity](../../app/src/main/kotlin/app/tekit/InstallActivity.kt) passes an [`InstallTarget`](../../app/src/main/kotlin/app/tekit/primary/apps/InstallTarget.kt) to `InstallViewModel`. The target stays fixed through file inspection, confirmation, Activity recreation and retries.

| Entry | Target | Available actions |
| --- | --- | --- |
| `InstallActivity` | Managed Profile | Primary can submit the package and handle Android confirmation with Daemon online or offline. |
| `OutsideInstallActivity` | Main User | A ready Daemon enables separate installation and MDM catalogue registration actions. When Daemon is offline, the preview offers Open tekit. |

Only the Main User window observes Daemon readiness. [InstallMode](../../app/src/main/kotlin/app/tekit/ui/InstallMode.kt) combines that availability with the workflow state to select the buttons. Retry repeats the failed operation. A pending installation result offers only Close.

The Managed Profile window uses Android's full `longVersionCode` to distinguish upgrades, reinstalls and downgrades. It displays that number when the version name is blank or missing. The Main User catalogue accepts version codes from 1 through 2,147,483,647. Primary rejects files outside that range before saving a catalogue entry or an install claim.

`InstallPackages.prepare` takes the installation target and accepts APK, APKS, APKM and XAPK. It reads a path directly or a seekable content descriptor. A plain APK has `AndroidManifest.xml` at the root. Bundles can supply APKs, an icon and OBB expansion files. For bundletool bundles, the importer selects the first variant from the `splits/` and `asset-slices/` entries. The base APK has no manifest `split` field. Default split selection considers device ABI and density, and the Managed Profile window also considers splits already installed there. Main User file actions reject bundles with OBBs.

The importer reads the base package name, version code and name, certificate MD5, file MD5, size and display label. For a bundle missing a label or icon, Primary may use a local installed app as a fallback for the Managed Profile. For Main User, the fallbacks are the package name and the system default icon. It rejects `app.tekit`, nonpositive version codes and unsigned APKs. `PreparedInstall` holds the files, digests and split mapping. The view model retains it across window recreation and hands it to the running operation. Registration results, confirmation prompts and retryable failures return it to the window. Success, an unconfirmed install or permanent window closure releases it once file I/O ends. [InstallPackage.kt](../../app/src/main/kotlin/app/tekit/primary/apps/InstallPackage.kt) · [ApkInspection.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ApkInspection.kt) · [InstallViewModel.kt](../../app/src/main/kotlin/app/tekit/ui/InstallViewModel.kt)

<a id="域内安装与卸载"></a>

## Managed Profile installation and uninstall

`InstallViewModel.installInProfile` chooses one installation path at dispatch. With a ready Daemon session, [`PrimaryProfileInstall`](../../app/src/main/kotlin/app/tekit/primary/apps/PrimaryProfileInstall.kt) sends the base-first APK set to `profile.install`. Daemon verifies the entry in `Settings.Global.install_whitelist` before opening the Managed Profile installer session. It commits the session and reports the installed package facts. An allowlist failure ends the operation before installation. When Daemon is offline, Primary uses its local `ProfileInstall` path. The chosen path applies to the entire request. [Profile install handler](../../daemon/src/main/kotlin/app/tekit/daemon/install/ProfileInstallHandlers.kt)

`ProfileInstall.install` opens a `MODE_FULL_INSTALL` session with Android's public `PackageInstaller` in the current profile. It checks each file digest while writing the base APK and selected splits, syncs each file and submits the session. Each submission has a private callback. Primary checks any session ID or package name supplied in the callback or confirmation Intent against that submission. Conflicting values leave the outcome unconfirmed. `ProfileInstall` reports typed failure reasons or returns the verified result with an optional launch Intent and any expansion file error. Both paths use `completeProfileInstall` to verify the package name, full version and selected split set in Primary's own package service, write expansion files and resolve the optional Open action. `InstallViewModel` maps these outcomes to user-facing messages. [ProfileInstall.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileInstall.kt) · [InstallStatusReceiver.kt](../../app/src/main/kotlin/app/tekit/InstallStatusReceiver.kt)

On AOSP Android 9, a new ordinary app install requested by tekit as an unaffiliated Profile Owner requires Android's confirmation. The framework applies a separate owner exemption to Device Owners and affiliated Profile Owners. Source access determines whether tekit may request installation. On a pending or blocked status, Primary reports a profile restriction on app installation or unknown sources when present. If policy permits installation but source access is missing, the page prompts the user to rerun Bootstrap. [Android 9 session decision](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/PackageInstallerSession.java#L307-L352) · [Profile affiliation](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L10729-L10756) · [Source policy](../primitives/03-install.md#工作资料的安装策略) · [Bootstrap grants](bootstrap-helper.md#部署授权)

| Android status | Window outcome |
| --- | --- |
| `STATUS_PENDING_USER_ACTION` | Opens Android's confirmation window and waits for a terminal status. A missing confirmation Intent leaves the outcome unconfirmed. |
| `STATUS_SUCCESS` | Reads the package through the profile's `PackageManager`. The package name, full `longVersionCode` and set of installed split names must match the submission. |
| `STATUS_FAILURE_ABORTED` | Reports cancellation and keeps the package available for an explicit retry. |
| `STATUS_FAILURE_BLOCKED` | Reports a system block or the applicable source policy restriction. |
| Other Android failure status | Reports a system install failure, including Android's own `STATUS_FAILURE_TIMEOUT`. |
| Missing or unrecognized status | Reports an unconfirmed outcome. |

On API 29 and later, a device-wide unknown-source restriction takes precedence over the per-profile source setting. Primary reports the device policy even when tekit also lacks source access. [Android user restrictions](../primitives/03-install.md#工作资料的安装策略)

Primary waits up to five minutes for each PackageInstaller callback. The first wait starts after submission. If Android requests confirmation, [`InstallConfirmation`](../../app/src/main/kotlin/app/tekit/ui/InstallConfirmation.kt) holds the request in the ViewModel until a resumed install window claims it. The window rechecks management access and launches Android's prompt once. The next callback wait starts after launch. Window recreation preserves a pending request and leaves an open system prompt alone. A failed launch, missing callback or uncertain submission leaves the result unconfirmed. The user can close the window and check My Apps. Primary never resubmits the package automatically.

The window can include Android's `EXTRA_STATUS_MESSAGE` and offers Retry on install failure. After a success receipt, Primary leaves the result unconfirmed if the package is missing, the read fails or the version or set of splits differs. The only action in this case is Finish. Verified success writes any bundled OBBs under `Android/obb/<package>` in the profile's shared storage. An OBB write error adds a warning to the success result. The Open action requires a launcher intent. [Android 9 policy rejection](emulator.md#android-9-域内安装受限) · [Android 9 install confirmation](emulator.md#android-9-域内安装确认)

In **My Apps (我的应用)**, Android owns uninstall confirmation. After `RESULT_OK`, [`ProfileApps.read`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt) supplies both the displayed rows and the full set of package names from the same Managed Profile query. Primary checks the target against the full set on the first successful read. Absence confirms removal. Presence reports that the package remains installed. If the window lost the requested package name or the inventory read failed, the outcome is unconfirmed. Retry after a read failure reloads the list. Once readback settles the result, a later reinstall updates the list independently. Android's result code distinguishes cancellation from other uninstall failures. [ProfileUninstall.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileUninstall.kt) · [AppsScreen.kt](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt)

<a id="域外文件登记与安装"></a>

## Main User file registration and installation

`PrimaryCatalogue` manages Outside Apps registration and `MainUserApps` handles package installation and its claims. Both use a ready Daemon session and write local records through `PrimaryState`. `PackageOperations.withLock` serializes registration and deletion, Main User package changes, catalogue refresh with claim reconciliation, and application of reviewed app list changes. The Outside Apps list derives its package scope from `mdmScope`, `managedApps` and unresolved `installClaims`. Catalogue rows establish registration. Primary checks the installed version of tracked packages even when a row is missing from the response. [PrimaryCatalogue.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryCatalogue.kt) · [MainUserApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/MainUserApps.kt) · [OutsideApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/OutsideApps.kt)

**Register catalogue row.** The file preview and registration each query `packages.versions` for the selected package. Registration checks the current Main User version again under the package operation lock. A known installed version must match the APK. If the installed version is unknown, the window asks the user to confirm. Primary saves the package in `mdmScope` before calling `mdm.rowWrite`. The row contains the base APK metadata and label, plus `appId=0`, `iconUrl=null`, `downloadUrl=""`, `type=0` and `rating=0`. If the row write definitely did not execute, Primary removes the scope entry added by that attempt. After registration succeeds, the user can return to the package details to start an install separately.

**Install package.** Primary requires membership in `mdmScope`, saves `InstallClaim(packageName, versionCode, claimedAt)`, marks the package in `PendingInstalls` and refreshes VPN configuration before dispatch. If the local record cannot be saved, the request stops. Primary adds the package to `managedApps` and settles its claim only when the receipt matches both the requested package name and version code. A different package or version, including a higher version, leaves the claim pending. If saving a confirmed result fails, the window shows installation success with a record warning. If a known installed package in `alwaysRunApps` was replaced, the window prompts for a device restart.

**Retry and recovery.** If installation definitely did not execute, Primary restores the previous claims for that package and version and restores its prior pending status. The source remains available for Retry. If installation may have executed, the window reports an unconfirmed outcome and offers Close. A refresh settles the claim on an exact Main User package and version match. For tracked packages missing from `mdm.apps`, Primary uses `packages.versions` on the same Daemon session. A failed read or missing answer leaves the claim pending. Settling the last claim clears the pending marker and refreshes VPN configuration. [Product State](state.md#业务写入边界)

<a id="域外安装-rpc"></a>

### Main User install result

`mdm.install` requires an attached Primary session, available Main User package services and an existing catalogue row whose package and version match the request. It accepts a nonblank package name other than `app.tekit`, positive `versionCode` and `timeoutMs`, and 1 to 64 descriptors in base-first order. Each descriptor maps to one `files` entry with a nonnegative size and a 32-character lowercase hexadecimal MD5. Daemon ensures the package's install allowlist entry through the framework install primitive before creating the session. The default Main User install window is 300 seconds. The RPC allows another 30 seconds for the reply.

Daemon verifies stream integrity before committing the session. A truncated stream, digest mismatch or reliable pipe error aborts the install. File sizes greater than zero specify the exact byte count. A system demand for user action returns `PERMISSION_DENIED`. Other commit failures return `INTERNAL`. After a success receipt the installer allows up to 15 seconds for the package service to report a version at or above the target. Daemon requests an MDM catalogue refresh and returns the installed facts from Main User as `MdmInstalled(packageName, versionCode, versionName)`, using the version code as text when the version name is blank. [RPC protocol](protocol.md) · [InstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt) · [Installer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/system/Installer.kt)

<a id="main-user-卸载和系统应用目录"></a>

## Main User removal and System Apps

**Delete registration.** After the user confirms catalogue deletion in Outside Apps, `mdm.rowDelete` removes the row and Primary clears the package from `mdmScope` on success. A catalogue refresh can cause the OEM management service to remove a package whose row is missing.

**Uninstall package.** After confirmation in Outside Apps or System Apps, `mdm.uninstall` removes the Main User package and refreshes the catalogue. The row stays registered until explicitly deleted. The RPC rejects `app.tekit` and the current Main User always-on VPN provider. It counts an already absent package as success and waits up to 60 seconds for a deletion result. A system demand for user action returns `PERMISSION_DENIED`. An internal deletion error counts as success if package readback confirms absence. Other deletion failures return `INTERNAL`. In Outside Apps, success or `NOT_FOUND` also clears the package's `managedApps` entry, claims and pending marker, and refreshes VPN configuration. If local persistence fails after uninstall or catalogue deletion, the window reports the completed operation and the save failure. [UninstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt)

**System Apps.** The list displays OEM catalogue rows outside Primary's file management scope and excludes `app.tekit`. A usable row needs a positive version code, nonnegative size, file and certificate MD5 values as 32 lowercase hexadecimal characters, and an HTTPS URL with a hostname. Its status is `INVALID`, `NOT_INSTALLED`, `UPDATE_AVAILABLE`, `INSTALLED` or `VERSION_AHEAD` according to row validity and Main User readback. Install and Update are available for `NOT_INSTALLED` and `UPDATE_AVAILABLE`, respectively. Primary checks the downloaded base APK against the row's package name, version, certificate, digest and positive expected size. A validation mismatch fails the stream. The install receipt reports the version observed in Main User. [SystemApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/SystemApps.kt) · [SystemAppsScreen.kt](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt)

Outside Apps and System Apps report a distinct message when an operation may have executed despite an RPC failure. Both lists reload after operations and offer Retry if the catalogue read fails. The refreshed rows and installed versions reflect the resulting device state. [AppsUiState.kt](../../app/src/main/kotlin/app/tekit/ui/AppsUiState.kt)

<a id="tekit-安装更新"></a>

## tekit self-update

`update.install` targets Primary in the selected Managed Profile. Companion setup handles deployment to Main User.

Primary reads `tekit/update/tekit.apk` from `tekit-<productVersion>-110.tar.zst` or from its first volume, `*.tar.zst.00`. For split releases the user supplies additional volumes when requested. `nextVolume(n)` uses one-based numbering, so volume 2 is `.01`. The archive reader rejects unsafe paths, a selection that starts after the first volume, and missing, duplicate, empty or oversized APK entries. The APK limit is 512 MiB. Primary reads the selected archive once for inspection and again for transfer, reusing the selected volumes. [UpdatePackage.kt](../../app/src/main/kotlin/app/tekit/primary/update/UpdatePackage.kt) · [Release archive](release.md)

The candidate must be a signed `app.tekit` base APK with the installed Primary's signer. Primary rejects Android version code downgrades. It reads the product version from the APK's `assets/tekit-version.properties` and compares the three numeric components of its `major.minor.patch` value against `BuildConfig.PRODUCT_VERSION`. It accepts the current product version or a higher one. Daemon accepts the fixed Android version name `tekit` and code `110`. [SelfUpdate.kt](../../app/src/main/kotlin/app/tekit/primary/update/SelfUpdate.kt) · [UpdateHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt)

`SelfUpdate` rejects concurrent requests. It checks the saved phase before opening the archive. An `INSTALLING` or `INSTALLED` record reserves the target across process restarts while Primary checks the outcome. The Settings window owns volume selection and can cancel inspection. Primary selects the ready Daemon connection after archive inspection and saves `INSTALLING` with the candidate's product version, Android version code, APK digest and start time before submitting the descriptor. Primary's application scope then owns the transfer and outcome, even if Settings closes. The RPC deadline covers one 600-second installation window and 30 seconds for the reply. Primary records `INSTALLED` only when the receipt matches both the requested Android version code and the APK digest. A definite failure records `FAILED`. Cancellation, a protocol error, an uncertain RPC outcome or a failure to save `INSTALLED` leaves the record at `INSTALLING` for readback. [SelfUpdate.kt](../../app/src/main/kotlin/app/tekit/primary/update/SelfUpdate.kt)

<a id="daemon-安装顺序与异常"></a>

### Installation order and recovery

Daemon requires an attached Primary session and its package and installer services. It rejects the update while tekit is a persistent process. It checks the signer and version code against Primary and verifies the APK stream before committing. Under the exclusive call, it ensures the install allowlist and writes the target to `Settings.Global.tekit_update_journal` before Android receives the commit. Daemon confirms the installed signer, exact Android version name and code, size and digest before returning `UpdateInstallReceipt(versionCode, md5)`. The receipt describes installation. Daemon starts the successor separately from that reply. [UpdateHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt) · [UpdateFlow.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt)

The journal records the selected Android user, target APK identity, previous APK path, readback deadline and remaining handoff attempts. Daemon checks unsettled installation every five seconds within the install timeout plus 60 seconds. It launches a successor only after confirming the target, with at most three handoff attempts. A live successor prevents another launch. A Daemon running from the verified installed APK retires the journal. Installation is submitted once. [UpdateRecovery.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateRecovery.kt)

`UpdateRecovery` checks results after startup, on Daemon attachment, after an install reply and at the recovery deadline. The running Primary's `BuildConfig.PRODUCT_VERSION` must match the saved `targetProductVersion`. Android must report the target version code, and the base APK at `ApplicationInfo.sourceDir` must match `targetMd5`. A missing product version, invalid digest, unreadable APK or mismatch leaves the target unconfirmed. These reads run on an I/O worker outside the record lock. Primary discards results if a new update replaced the record during the read. [UpdateRecovery.kt](../../app/src/main/kotlin/app/tekit/primary/update/UpdateRecovery.kt)

| Saved phase | Settlement |
| --- | --- |
| `INSTALLING` or `INSTALLED` | A confirmed target records `COMPLETE`. An unconfirmed target stays pending for the install window plus 60 seconds from its recorded start time. A future start time allows at most one full window in the current process. When the deadline expires or the start time is missing, recovery records `FAILED` with the readback issue. |
| `FAILED` | A later read confirming the target settles to `COMPLETE`. |

If Primary cannot persist the readback result, it reports the error and retains the saved record. An I/O error while settling a pending target schedules one more check after five seconds. Process startup and Daemon attachment can also trigger recovery.

<a id="升级与代码位置"></a>

## Implementation constraints

Keep install descriptors, expected sizes and digests in the same order. Catalogue rows, pending requests and installed package observations each have their own source of truth. Daemon serializes runtime writes to the device install allowlist within its exclusive operations. Daemon consumes the update descriptor once for the Primary install session. Primary owns `UpdatePhase` and the installation recovery record. Daemon reports installed APK identity. [Protocol](protocol.md) · [State](state.md)
