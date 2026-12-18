# mdm

Implementation contract for the OEM MDM catalogue and application-list sync: provider reads and
writes, tekit's self registration, refresh calls, the application-list plan/apply and the App-side
OEM API client. Platform provider/API constraints are in
[`primitives/02-mdmservice.md`](../primitives/02-mdmservice.md),
[`primitives/03-install.md`](../primitives/03-install.md) and
[`primitives/04-api-server.md`](../primitives/04-api-server.md); the wire DTOs are in
[protocol.md](protocol.md).

Code: [`MdmCatalog.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt),
[`SelfRegistration.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt),
[`MdmHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmHandlers.kt),
[`MdmAppHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmAppHandlers.kt),
[`AppListHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListHandlers.kt),
[`AppListCodec.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListCodec.kt),
[`AppListValidation.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListValidation.kt),
[`AppListPlan.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListPlan.kt),
[`HelperPolicyStore.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/HelperPolicyStore.kt),
[`install/FrameworkInstall.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/FrameworkInstall.kt),
[`install/InstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt),
[`install/UninstallHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt),
[`update/UpdateFlow.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt),
[`update/UpdateHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt),
[`MdmApi.kt`](../../app/src/main/kotlin/app/tekit/MdmApi.kt),
[`ApiClient.kt`](../../app/src/main/kotlin/app/tekit/ApiClient.kt),
[`AppListDecoder.kt`](../../app/src/main/kotlin/app/tekit/AppListDecoder.kt),
[`AppListSync.kt`](../../app/src/main/kotlin/app/tekit/AppListSync.kt),
[`SystemApps.kt`](../../app/src/main/kotlin/app/tekit/SystemApps.kt). Install/uninstall mechanics are in
[installation.md](installation.md); removal of the main-side self row and refresh calls in
[removal.md](removal.md).

## Catalogue provider

`MdmCatalog` uses `ProviderClient` with authority `MDM_SERVICE_APP_INFO_AUTHORITY` and the fixed URI
`content://<authority>/policy`. The upstream provider accepts the camelCase key names on writes
(`appId`, `name`, `icon`, `packageName`, `downloadUrl`, `type`, `size`, `versionCode`, `versionName`,
`isLimitVersion`, `appSignature`, `md5`, `rating`) and the uppercase columns (`APP_ID`, `NAME`,
`ICON`, `PACKAGE_NAME`, `DOWNLOAD_URL`, `TYPE`, `SIZE`, `VERSION_CODE`, `VERSION_NAME`,
`APP_SIGNATURE`, `MD5`, `RATING`) on reads and the selection (`PACKAGE_NAME=?`). The provider drops
the projection and sort order; an insert's returned URI is the `_id`, not tekit's `appId`, and is
ignored. Every write is one provider call; a multi-row change is not a transaction. `upsert` is
update-then-insert on a zero-row update, so a partial batch is repeatable. A missing/NULL column
reads as the row default (`""`, `0`, `0L`, `0f`); `icon` is null when absent. `isLimitVersion` is
written as NULL.

`MdmCatalog` operations: `queryAll` (provider order), `queryByPackage`, `upsert`, `delete` (returns
rows matched) and `sendRefreshBroadcast(context)`. It owns only the provider CRUD and the refresh
broadcast; the self row's display-identity borrow is a product policy in `SelfRegistration`.

`sendRefreshBroadcast` sends `ACTION_REFRESH_SERVICE_DATA`
(`com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA`) to
`com.iflytek.mdmservice/com.iflytek.mdmservice.receiver.MdmRefeshServiceData` with extras
`isOnlyWhiteList=true`, `syncApplist=1`, `serviceSyncWhiteUrl=true`. The service has no completion
signal; the call sleeps a fixed 2 s and returns. The provider stays authoritative.

`HelperPolicyStore` uses `MDM_SERVICE_HELPER_AUTHORITY` with the same `/policy` URI, writes lowercase
`device`/`type` keys and selects uppercase `DEVICE=?`. tekit owns exactly two rows:
`USB_ADB_DEVICE = "{3:1,19:1}"` and `BLUETOOTH_DEVICE = "{2:1}"`; type is `1`; `remove(device)`
deletes only that device payload. The policy rows are device state; their Ensure use is in
[daemon.md](daemon.md).

## Self row

`SelfRegistration` writes only tekit's own `APP_INFO` row. Its facts are the shared installation
build, supplied as `SelfMetadata` from the attached Managed Primary session or from an
installation's build facts; there is no per-user version.

| Field | Value |
| --- | --- |
| `appId` | `SELF_APP_ID` (1922656) |
| `name` | borrowed row name, else `"tekit"` |
| `iconUrl` | null |
| `packageName` | `app.tekit` |
| `downloadUrl` | `SELF_DOWNLOAD_PREFIX + md5 + ".apk"` |
| `type` | borrowed row type, else `0` |
| `size`, `versionCode`, `versionName`, `signature`, `md5` | `SelfMetadata` values |
| `rating` | `5.0f` |

`row(metadata, borrowed)` builds the row without writing; `write(metadata, borrow, upsert)` builds
and writes it; `assert(metadata, catalog)` and `assert(session, catalog)` borrow the display
identity from the current catalogue and upsert the row. The borrow is the product's self-row
display-identity policy: `borrowDisplayIdentity(rows)` picks a random catalogue row with a non-blank
package name, a package other than `app.tekit` and a non-blank name, and returns its `name`/`type`,
or null when none exists. The borrow is re-read on each assert; the row's own previous name is never
a source and the icon stays null. `SelfRegistration` does not ensure the install whitelist, send the
refresh or require a Companion session.

Self-row writers and their guards:

| Caller | Row write | Refresh |
| --- | --- | --- |
| `companion.setup` | Before the main install, from the Managed Primary session's build; the row verifies version/md5 after install | Explicit in the setup composition after the install/whitelist branch |
| `update.install` | Only when the main Companion is installed at call start: target row from the request metadata, then rewritten to the installed main version; a failure restores the row from the attached main session when it is still current | Explicit in the update composition in both branches |
| `mdm.appListApply` | Only while the main Companion is installed (`AppListSelfRow.assertIfInstalled`), from the attached primary session | After the apply |
| `companion.remove` | Removes the self whitelist entry then deletes the self row when mdmservice is installed; a failed run re-asserts the row and whitelist when a main session is attached | After helper-policy removal and after the self-row delete |

The bootstrap helper ensures `app.tekit` in the install whitelist and writes no self row. A companion
attach or a daemon start writes no self row. An application-list apply with no main Companion writes
no self row and does not remove an existing stale row; explicit removal owns that deletion.

## Catalogue methods

`MdmHandlers` registers `ifly.login`.

`MdmAppHandlers` registers `mdm.apps`, `mdm.rowWrite` and `mdm.rowDelete`.

- `mdm.apps` reads all rows in the main-user package scope and folds them to one per package (the row
  with the highest `versionCode` wins; blank names and `app.tekit` are skipped), then pairs each
  with the installed version in the main user. `installedVersion` uses `versionCode` and
  `versionName` (fallback to the code as text); `NOT_FOUND` means not installed. At most 1024
  packages are listed and `truncated` reports whether more existed.
- `mdm.rowWrite` rejects blank package names, `app.tekit`, `versionCode <= 0`, negative size and a
  non-finite rating, then upserts the row and sends the refresh (`MdmRowOperations.write`). It does
  not touch a package.
- `mdm.rowDelete` rejects `app.tekit`, deletes all rows for the package, and sends the refresh only
  when at least one row was removed (`MdmRowOperations.delete`). It does not touch a package.

`mdm.install` requires a matching catalogue row before installing and never writes or deletes a row.
Its composition is the framework install primitive (validate, main-user install whitelist, one
PackageInstaller session) followed by the explicit refresh (`MdmInstallOperation`). `mdm.uninstall`
removes the package from the main-user install whitelist, uninstalls it from the main user and sends
the explicit refresh; it leaves the catalogue row to `mdm.rowDelete`. `app.tekit` is refused by both
`mdm.install` and `mdm.uninstall`; its installation is owned by `update.install` and `companion.setup`,
and its removal by `companion.remove`. See [installation.md](installation.md).

### Refresh call sites

`sendRefreshBroadcast` is called by exactly these MDM compositions:

| Path | When |
| --- | --- |
| `mdm.rowWrite` | After the row upsert, always |
| `mdm.rowDelete` | Only when at least one row was deleted |
| `mdm.install` | After the install primitive's session |
| `mdm.uninstall` | After the package uninstall |
| `mdm.appListApply` | After the selected changes and the guarded self row |
| `update.install` | Main present: after the main install and row rewrite, before the managed install. Main absent: after the managed install |
| `companion.setup` | After the existing-whitelist branch or the main install |
| `companion.remove` | After helper-policy removal (when mdmservice is installed) and after the self-row delete |

`FrameworkInstall`, the bootstrap shell install, `mdm.appListPlan` and `managedProfile.delete` send
no refresh. The refresh is an MDM-service operation with a fixed 2 s settle wait and no completion
signal; the next provider read decides. A missing mdmservice is skipped where noted in
[removal.md](removal.md); a catalogue read does not imply an installed service.

## Application list

`mdm.appListPlan` and `mdm.appListApply` take one gzipped payload on `callWithFile`. `AppListCodec`
bounds the upload to 4 MiB compressed and 16 MiB decompressed, rejects empty input, invalid gzip and
invalid JSON as `BAD_REQUEST`, and decodes with strict `WireJson`. `AppListValidation` checks every
`dataList` entry's package name (`[A-Za-z0-9._]{1,255}`), rejects duplicates, trims/drops duplicates
from `keepPackages` and validates those names. Any violation rejects the whole request before the
catalogue is read.

`AppListPayload(dataList: List<AppListEntry>, keepPackages: List<String>)`; an `AppListEntry` is
`appId: Long`, `name`, `iconUrl`, `packageName`, `downloadUrl`, `signature`, `md5`, `size: Long`,
`versionCode: Int`, `versionName`, `rating: Double`, `source: Int`. `AppListEntry.toRow()` maps
`iconUrl` to `MdmRow.iconUrl`, `source` to `MdmRow.type`, and the rest one-for-one (rating narrowed
to `Float`).

`AppListPlanner.compute(current, payload, selfRow)`:

- excludes `app.tekit` and the self package from desired and current;
- incoming package absent from the catalogue → `INSERT`, fields empty;
- existing package with a different `name` or `versionCode` → `UPDATE` with those field changes;
  an update writes the whole incoming row;
- current package absent from `dataList`, not in `keepPackages`, not tekit and not already planned →
  `DELETE` candidate;
- entries are sorted by package name; `synced` is `dataList.size`;
- tekit's own row never appears in the plan.

`mdm.appListApply(params.selected)` has a `Mutex` serialising read-plan-write; `Plan` is read-only
and not serialised. Apply recomputes the plan against the catalogue at call time (the App's earlier
plan is not trusted), applies only selected `(packageName, change)` pairs with
`AppListChangeKey`, then re-asserts tekit's self row from the attached primary session only while
the main Companion is installed (`AppListSelfRow.assertIfInstalled`), sends the refresh, and returns
`synced, inserted, updated, deleted, rows`. A batch is not a transaction; repeating an apply is
idempotent because each write is per package and a zero-row update inserts.

App side:

- `iflyLogin` reads the OEM login state through the daemon; the state must be logged in
  (`userId` non-empty and not `"0"`, school and class present) before the list is fetched.
- `MdmApi` builds the signed V7 form for `/mdm/dev/queryApplicationByConditionV7` with
  `classId`, `devId = Build.MODEL`, `platformId = "563542604814225408"`, `schoolId`,
  `serviceDueFlag = "0"`, and `userId` only when it parses as positive. The signature uses the
  lowercased `param=<json>&timeStamp=<t>` source and a 16-character salt; headers include
  `S-Auth-Nonce`, `S-Auth-Version: 1`, `S-Auth-Timestamp`, `S-Auth-GroupId`, `User-Agent:
  ShieldAndroidSDK`, `S-SDK-Version: 1.0.6`, `S-Auth-Stage: RELEASE`, `S-Auth-AppId` and the
  HMAC-SHA256 `S-Auth-Signature` of `path|nonce|timestamp|appId`. Credentials come from
  `BuildConfig.MDM_SDK_*`.
- `AppListDecoder` reads the OEM response leniently (`list`/`dataList`, flat or under `data`), filters
  by `devModels` (`Build.MODEL`) and `proIds` (login `grantType`), drops unusable/duplicate entries
  and returns the drop counters. `AppListSync` keeps the fetched entries between plan and apply,
  builds the keep set `managedApps + mdmScope + installClaims`, and rejects an apply whose `synced`
  count differs from the retained entries.
- `ApiClient` uses the boot host's private passthrough when the status probe is available; without
  it, it posts directly over HTTPS and falls back to the passthrough only on the public listener's
  boot `403`. It rejects non-HTTPS and loopback URLs, follows at most three HTTPS redirects by hand,
  and bounds the compressed response (4 MiB), decompressed text (16 MiB) and error excerpt (4 KiB).
- `SystemApps` lists catalogue rows after removing managed and scoped packages; its install path
  validates the downloaded APK against the row (package, version, signature, size, MD5) and writes
  the row/installs the package through `mdm.install` without adding the package to the managed
  state. Its uninstall path calls `mdm.uninstall` (whitelist removal, uninstall and refresh) and
  leaves the row. See [installation.md](installation.md).

## Upgrade notes

- Provider key case and the `/policy` URI are fixed by the OEM service. A new writable column must be
  added to both the camelCase write keys and the uppercase read columns; `isLimitVersion` is
  currently written NULL and has no read path.
- `upsert` is update-then-insert; a multi-row operation is not a transaction. A retryable plan must
  tolerate a partial batch. The refresh broadcast has a fixed 2 s settle wait, not a completion
  guarantee; the next provider read decides.
- Self rows borrow a display identity from another named catalogue row; the policy belongs to
  `SelfRegistration`, not the catalogue CRUD. The borrow excludes `app.tekit`, blank packages and
  blank names; the self row's icon is always null and its download URL is derived from the APK MD5.
  A new self-row field or URL scheme changes the download bridge and the App-side update.
- `mdm.rowWrite`/`mdm.rowDelete` never touch a package; install/uninstall never touch a row. The
  catalogue row is the ownership boundary between the store and the installer. The install
  primitive owns the package's install-whitelist entry and sends no refresh; `mdm.uninstall` removes
  the package's whitelist entry before uninstalling and sends the refresh.
- The application-list upload is compressed and untrusted; both byte bounds, the package-name check,
  duplicate rejection and strict JSON are part of the contract. Changing the payload shape requires a
  matching App encoder and daemon decoder in one release.
- Refresh call sites are the table above; the refresh is a separate MDM-service operation, not part
  of the install primitive or the bootstrap. A new write path that changes MDM-visible state decides
  explicitly whether the OEM service needs a refresh. `FrameworkInstall`, the bootstrap shell
  install and `managedProfile.delete` are not refresh callers.
- The MDM API credentials are build inputs; a missing `mdm-sdk.properties` leaves the fields empty
  and the signed request fails with `INTERNAL` (see [release.md](release.md)).

## Code paths

| Path | Role |
| --- | --- |
| `daemon/.../mdm/MdmCatalog.kt` | Provider reads/writes, refresh broadcast |
| `daemon/.../mdm/MdmHandlers.kt`, `MdmAppHandlers.kt` | `ifly.login`, apps, row write/delete |
| `daemon/.../mdm/SelfRegistration.kt` | Row-only self row and its display-identity borrow |
| `daemon/.../mdm/HelperPolicyStore.kt` | USB/Bluetooth helper-policy rows |
| `daemon/.../mdm/AppListHandlers.kt`, `AppListCodec.kt`, `AppListValidation.kt`, `AppListPlan.kt` | Application list |
| `daemon/.../install/FrameworkInstall.kt`, `InstallHandlers.kt`, `UninstallHandlers.kt` | Install primitive, install/uninstall compositions and refresh |
| `daemon/.../update/UpdateHandlers.kt`, `UpdateFlow.kt` | Installation update, row rewrite and refresh |
| `app/.../MdmApi.kt`, `ApiClient.kt`, `BootNetworkProbe.kt`, `BootNetworkRelay.kt` | OEM API and boot passthrough |
| `app/.../AppListDecoder.kt`, `AppListSync.kt` | List decode, keep set, plan/apply client |
| `app/.../SystemApps.kt`, `SystemAppStatus.kt` | System-app store tab |
| `boot/rewriter/*` | Host mock/passthrough (see `boot/README.md`) |
