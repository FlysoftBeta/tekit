# MDM catalogue and app list sync

The OEM `mdmservice` Provider owns the catalogue in Main User (Android user 0). Daemon reads and writes its rows and queries Android's Main User package service for the installed version. Primary owns the local tracking records and the selection of catalogue changes. Registration writes catalogue metadata. Installation is a separate package operation whose result comes from Android's package service. [Package operations](installation.md) · [Product State](state.md) · [RPC protocol](protocol.md)

## Catalogue readback and app lists

Android reports the installed version as a 64-bit `longVersionCode`. The OEM catalogue uses a 32-bit target version. Primary widens the target before comparing versions for display, registration or claim settlement. For example, installed version `4294967410` is ahead of catalogue version `114` and leaves a claim for `114` pending.

`mdm.apps` returns one entry per catalogue package, retaining the row with the highest `versionCode`. It skips blank package names and `app.tekit`, preserves the Provider's package order, and sets `truncated` when more than 1,024 packages qualify. Each `MdmApp` pairs the catalogue metadata in `row` with the observed `installedVersionCode` and `installedVersionName` from Main User. Both installed fields are null when Android reports that package absent. A blank installed version name falls back to the installed version code as text. [MdmAppHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmAppHandlers.kt)

| List | Scope and source |
| --- | --- |
| **My Apps** | `ProfileApps` reads installed apps from the Managed Profile package service. It excludes Android system packages and tekit. The list works independently of Daemon and the Main User catalogue. Installation uses Daemon's Managed Profile installer when a ready session exists and Primary's local system-installer path otherwise. |
| **Outside Apps** | Primary tracks the union of `mdmScope`, `managedApps` and packages with unresolved `installClaims`. The catalogue supplies registration. Android supplies installed versions. A claim supplies the pending-install indication. |
| **System Apps** | The OEM catalogue supplies the list, excluding packages tracked in Outside Apps and `app.tekit`. For a usable row, comparison of the installed and catalogue version codes determines whether the package is absent, an update is available, the versions match or the installed version is ahead. Install and update use the download metadata from the row. |

For Outside Apps, a returned row confirms registration. A missing row means unregistered only when the catalogue response is complete. Primary uses the installed versions returned alongside rows and calls `packages.versions` for tracked names missing from the response. The package service can confirm an installed app even when its registration is missing or unknown.

If `mdm.apps` fails while the session is live, Primary checks all tracked packages through `packages.versions`. An exact installed version can settle a pending claim. Registration stays unknown, and Settings shows the catalogue error and a retry action. Row actions stay disabled until the catalogue loads.

`MainUserApps` uses one ready Daemon session for the refresh. Only an exact package and installed version match settles an install claim. Reload clears the displayed observations, and a session change discards outstanding reads from that session. [ProfileApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt) · [MainUserApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/MainUserApps.kt) · [OutsideApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/OutsideApps.kt) · [SystemApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/SystemApps.kt) · [AppsUiState.kt](../../app/src/main/kotlin/app/tekit/ui/AppsUiState.kt)

## Registration and Main User package operations

| Operation | State and result |
| --- | --- |
| Catalogue registration (`mdm.rowWrite`) | For an Outside Apps file, Primary records the package in `mdmScope` and sends the APK metadata to Daemon. A known version mismatch blocks registration, and an unknown version requires confirmation. Daemon upserts the catalogue row and requests a refresh. |
| Catalogue deletion (`mdm.rowDelete`) | Daemon deletes the package's catalogue rows and requests a refresh when it removed any. Primary clears `mdmScope` for the package after RPC success. An OEM catalogue refresh can cause the management service to remove an app whose row is missing. |
| Package install (`mdm.install`) | Daemon requires a catalogue row with the requested package name and version code. Its result reports the installed version observed in Main User. Primary records successful Outside Apps file installs in `managedApps` and settles their claims. |
| Package uninstall (`mdm.uninstall`) | Daemon removes the package from Main User and refreshes the catalogue. The catalogue row stays registered. In Outside Apps, a successful removal or confirmed absence clears the managed install record and claims for that package. |

`PrimaryCatalogue` handles Outside Apps registration and deletion. `MainUserApps` handles package installation and uninstall. Both share the `PackageOperations` lock with claim reconciliation and `PrimaryAppList` Apply. [PrimaryCatalogue.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryCatalogue.kt) · [PackageOperations.kt](../../app/src/main/kotlin/app/tekit/primary/apps/PackageOperations.kt)

`mdm.rowWrite` rejects blank package names, nonpositive version codes, negative sizes and nonfinite ratings. The ordinary catalogue and package mutation methods exclude `app.tekit`, which has its own lifecycle. [Outside file registration and install](installation.md#域外文件登记与安装) · [Main User removal and System Apps](installation.md#main-user-卸载和系统应用目录)

## Provider and refresh contract

`MdmCatalog` accesses the Provider's `/policy` path through `ProviderClient`. Writes use camelCase keys and reads and selections use uppercase underscore column names. For example, the write key `packageName` maps to `PACKAGE_NAME`, and per-package operations use `PACKAGE_NAME=?`. The row's `iconUrl` and `signature` map to the write keys `icon` and `appSignature`. Writes set `isLimitVersion` to null. Missing or null columns read as empty text or zero according to type, with a nullable icon.

An upsert updates matching rows, then inserts if the update matched none. The URI returned by insert identifies the Provider's `_id`. Each Provider write commits separately, so a batch failure can leave some changes applied. The operation that changes the catalogue or package state requests the OEM refresh. Daemon waits two seconds after the request. The OEM service supplies no completion callback, so a subsequent Provider query establishes the observed catalogue state. [MdmCatalog.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt) · [Provider primitive](../primitives/02-mdmservice.md)

## tekit catalogue row

`SelfRegistration` builds the `app.tekit` row using build metadata from the attached Primary session. The metadata includes version code and name, size, signature and file digest. Android's per-user package queries establish whether Primary and Companion are installed and which version each user sees.

Companion setup registers this row and Companion removal deletes it. Both catalogue sync and Primary updates leave the row untouched. [SelfRegistration.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt) · [Companion setup](daemon.md) · [Update order and recovery](installation.md#installation-order-and-recovery) · [Companion removal](removal.md)

<a id="应用列表计划与提交"></a>

## App list planning and submission

Primary reads OEM login information through `ifly.login` and requests the catalogue for the recorded school and class. The login state requires a nonempty `userId` other than `"0"`. Primary normalizes the OEM response and filters entries by device model and product line (`grantType`). Review leaves changes for packages in Primary's saved `appListBlocklist` unchecked by default. The user can select those changes. [PrimaryAppList.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryAppList.kt) · [AppListDecoder.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/AppListDecoder.kt) · [AppListReviewDialog.kt](../../app/src/main/kotlin/app/tekit/ui/AppListReviewDialog.kt)

`mdm.appListPlan` and `mdm.appListApply` require an attached Primary session and one `callWithFile` descriptor carrying gzip-compressed, strict JSON. The limits are 4 MiB compressed and 16 MiB decompressed. Before reading the Provider, Daemon rejects malformed input or duplicate package names in `dataList` with `BAD_REQUEST`. Package names must match `[A-Za-z0-9._]{1,255}`. Daemon removes blank entries and duplicates from `keepPackages` before validating the remaining names. In the uploaded `AppListPayload`, `dataList` carries the normalized entries, and `keepPackages` comes from the Outside Apps tracking scope. Mapping an entry to a catalogue row converts `source` to `type` and `rating` from `Double` to `Float`. [AppListCodec.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListCodec.kt) · [AppListValidation.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListValidation.kt)

| Comparison with current catalogue | Candidate |
| --- | --- |
| Uploaded package has no catalogue row | `INSERT` |
| The uploaded display name or version code differs from the matching catalogue row | `UPDATE` with changed fields. Applying the change writes the full incoming row. |
| Catalogue package is absent from both `dataList` and `keepPackages` | `DELETE` |

Plan is read-only and sorts changes by package name. Primary retains the exact plan, uploaded entries and Daemon session for review. A new fetch replaces the previous plan, and a session change expires the review. An empty plan goes straight to Apply with no selections. For Apply, Primary serializes the submission with Main User app operations and rebuilds the keep set from current records.

Daemon serializes Apply, recomputes the plan against a fresh Provider read and applies only selected `(packageName, change)` pairs present in that plan. The plan excludes `app.tekit` from all three change types. An empty selection writes no rows. Daemon requests a refresh and reads the Provider again. `synced` counts uploaded entries, `inserted` and `updated` count applied candidates, `deleted` counts removed rows, and `rows` counts all rows from the final Provider read. [AppListPlan.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListPlan.kt) · [AppListHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListHandlers.kt) · [AppListReviewState.kt](../../app/src/main/kotlin/app/tekit/ui/AppListReviewState.kt)
