# Product state and persistence

Primary owns the product record in the Managed Profile. [`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) serializes saves and publishes them through [`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) as the `state` in a [`PrimarySnapshot`](../../app/src/main/kotlin/app/tekit/primary/PrimarySnapshot.kt). Daemon receives device policy over RPC. Companion receives two saved preferences through the [Companion connection](bridge.md#profile-status-sharing). See [App startup and role checks](app.md#runtime-selection-and-authority).

<a id="记录与恢复"></a>

## Record loading and saves

[`AppStateStore`](../../app/src/main/kotlin/app/tekit/state/AppStateStore.kt) serializes loading, seeding, and updating `app-state.json` in Primary's device-protected `files/` directory. At startup, if the file is missing, [`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) creates the record with `companionSetupIntent=PENDING` and `installerConfigPending=true` and saves it before publication.

If the initial read or seed write fails, Primary keeps the product record unavailable. Settings reports preparation failure for the matching Bootstrap request. A later Settings request can retry in the same process. Concurrent requests share the load in progress. Successful recovery clears the matching load error. If the record fails decoding, Primary preserves the file and leaves the record unavailable for that process. Settings identifies the invalid file and omits parser output, which can include saved values.

Successful loading enables product writes. Primary publishes the VPN configuration and starts configuration-dependent services only when the record has `installerConfigPending=false`. Each update loads the committed record and requires it to be present and decodable. The store writes the new record as UTF-8 to `app-state.json.tmp`, calls `fsync` on the file, and replaces the destination using `ATOMIC_MOVE` and `REPLACE_EXISTING`. An I/O failure during that write attempts to remove the temporary file and reports the error. Primary publishes the saved state only after the store succeeds.

<a id="产品记录-schema-3"></a>

## Schema 3

[`AppState`](../../app/src/main/kotlin/app/tekit/state/AppState.kt) is the persisted record.

| Field | Type | Default and meaning |
| --- | --- | --- |
| `version` | `Int` | Required JSON integer. The current value is `3`. |
| `config` | `AppConfig` | Required object. A saved record must contain `autoActivation`. See [Configuration](#configuration) for fresh-install defaults. |
| `installerConfigPending` | `Boolean` | Optional JSON boolean. Defaults to `false` when omitted. Primary seeds `true` for a new record. Controls eligibility for [installer configuration](#installer-configuration). |
| `companionSetupIntent` | `CompanionSetupIntent` | `DONE` on decode if omitted. A new record is seeded with `PENDING`. The other value is `MANUAL_ONLY`. |
| `companionInstalled` | `Boolean` | `false`. Primary saves a positive Main User package readback from the current Daemon session even if setup is incomplete. A live Companion connection also confirms installation. Confirmed absence from removal or a Main User package check clears the record. |
| `dockOpenMode` | `DockOpenMode` | `OFF`. The other modes are `HOME` and `OVERLAY`. |
| `vpnWanted` | `Boolean` | Required. A fresh install saves `true` for Primary's Network switch. |
| `managedApps` | `List<String>` | `[]`. Package names for confirmed Main User file installs. |
| `mdmScope` | `List<String>` | `[]`. Package names tracked by Main User catalogue registration. |
| `installClaims` | `List<InstallClaim>` | `[]`. An unresolved Main User file install records `packageName: String`, `versionCode: Int`, and `claimedAt: Long`. |
| `appListBlocklist` | `List<String>` | `[]`. Package names excluded by default from proposed catalogue changes. |
| `display` | `DisplayState` | `baseDensity: Int?`, `targetDensity: Int?`, and `trial: DisplayTrialState?` default to `null`. A trial contains `density: Int` and `startedAt: Long`. |
| `update` | `UpdateState` | `phase: UpdatePhase` defaults to `IDLE`, `targetProductVersion: String` to `""`, `targetVersionCode: Int` to `0`, `targetMd5: String` to `""`, `startedAt: Long` to `0`, and `detail: String?` to `null`. |
| `logFilter` | `LogFilter` | Sources `LOGCAT` and `DMESG`, with an empty level set and keyword list. |

The update phases are `IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`, and `FAILED`. Log levels are `VERBOSE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, and `FATAL`. An empty level set or keyword list leaves that criterion unrestricted.

## Codec and upgrades

[`AppStateCodec`](../../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt) uses strict JSON with `encodeDefaults=true`, `explicitNulls=true`, `ignoreUnknownKeys=false`, and `isLenient=false`. The Primary store requires valid UTF-8 and a root object with an integer `version`. Schema 3 requires explicit JSON booleans for `config.autoActivation` and `vpnWanted`. Missing, quoted, numeric or null switch values invalidate the record. Other optional fields use their Kotlin defaults. Malformed JSON, unknown fields or enum values, missing required fields, newer versions, missing upgrade steps, and steps that produce the wrong version cause `IllegalArgumentException`. Encoding requires `CURRENT_VERSION`.

Schema `3` is the supported version and the upgrade table is empty. The upgrade infrastructure looks up each step by source version and requires it to produce exactly the next version. When a complete chain decodes successfully, the store copies the source to `files/backup/app-state.json.v<sourceVersion>` before replacing the record. A backup failure aborts the replacement.

## Configuration

| `AppConfig` field | Default |
| --- | --- |
| `blockTelemetry`, `useLocalPolicy`, `autoActivation` | `true` |
| `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `findProcess` | `false` |
| `alwaysRunApps` | `[]` |
| `localPolicy` | `teaManage`, `userStrategy`, `devStrategy`, `wobSite`, and `appSite` are all `true`. |
| `logCollect` | `enabled=false`, `bootTrigger=false`, `keywords=[]`, `presets=[]`, `windows={}`, and `bufferMegabytes=64`. |

`logCollect.windows` maps trigger names to `LogWindow` entries. The default window captures `before=1000` and `after=500` lines. `before=null` selects the entire system buffer. `LogWindow.MAX_BEFORE` is `10000` for finite windows.

`AppState.toDevicePolicy()` projects `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `autoActivation` and `alwaysRunApps` from `AppConfig`. It derives `dockAssistant` from `dockOpenMode == HOME` and `companionInstalled`. The app uses the telemetry, local policy, process lookup and log collection settings. `blockTelemetry` is a saved configuration field accepted by the installer payload and published to the Rewriter in `VpnConfig`. `PrimaryDaemonSession` submits policy during the handshake and when a save changes the projected policy on a ready session. It serializes these submissions and reads the latest saved policy while holding the policy lock. A change to `logCollect` schedules a separate refresh in `PrimaryLogs`.

<a id="编解码与升级"></a>

### Installer configuration

Bootstrap transports the installer payload in the `app.tekit.installer.APP_CONFIG` extra as unwrapped standard Base64. [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) reads the extra only when the [startup request](protocol.md#bootstrap-回执) matches its Android user ID and compiled product version. An explicit request for a different target leaves the pending configuration untouched. `PrimaryState.prepareSettings` waits for the record to load and considers the payload only when `installerConfigPending` is `true`. A record with the field omitted is ineligible even if all its configuration values match the defaults.

[`InstallerAppConfig`](../../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt) validates the Base64, UTF-8, and strict `AppConfig` JSON. A valid payload replaces `config`, with omitted fields filled from `AppConfig` defaults. An absent, empty, or invalid payload keeps the current configuration. Primary logs invalid input.

The top-level [installer option](../../boot/README.md#installer-config) `installCompanion` defaults to `true`. A matching startup request with `app.tekit.installer.INSTALL_COMPANION=false` selects `MANUAL_ONLY` even if the optional `appConfig` is missing or invalid. Otherwise Primary keeps the current setup intent. The choice leaves `companionInstalled` untouched.

While installer configuration is pending, a successful Settings preparation saves the resulting configuration and setup intent and clears `installerConfigPending` in one atomic record replacement. Subsequent deployments leave both values intact. An explicit user configuration save also clears the field in the same write. Saves for other operations preserve the field. `PrimaryState` signals `PrimaryRuntime` once, after publishing the first settled record from disk or a successful write. That record supplies the initial policy and log configuration. Subsequent edits schedule updates only for the affected settings.

If loading or saving fails, Primary reports a [preparation failure](bootstrap-helper.md#primary-就绪) for that startup request. The Provider returns the request token alone under `preparationFailed`. The record contents and error details stay local. A failed save leaves the published record in use. If preparation ends before the save commits, a later preparation can retry the pending record, including after Primary restarts.

<a id="已共享偏好的读取"></a>
<a id="shared-preference-record"></a>

## Shared preferences

[`SharedPrimaryPreferences`](../../app/src/main/kotlin/app/tekit/state/SharedPrimaryPreferences.kt) is the projection of `config.autoActivation` and `vpnWanted`. `IPrimaryBridge.sync(nonce, companion, accessibilityConnected)` and `readPreferences(nonce)` read the projection supplied by `PrimaryState.sharedPrimaryPreferences`. The bridge supplies values once Primary has loaded the record and `installerConfigPending` is false. An interrupted first setup leaves the shared snapshot unavailable until Primary saves the configuration. Only the store can seed or upgrade a record.

Primary's product record is the only source of these preferences. Companion exposes each successful sync on the current connection as `livePrimaryPreferences`, an in-memory value that is `null` while the connection is unavailable. The preference display, automatic Activation, VPN forwarding and Dock eligibility depend on that live value. Android's persisted URI permission lets Companion reopen the bridge, and Android's VPN policy records Main User's local configuration. Companion uses the attempt and boot suppression markers to skip repeated or suppressed automatic attempts. The Main User Ensure engine in Daemon writes `Settings.Global.tekit_auto_activation_enabled`, which can veto an automatic attempt. An attempt requires both a live, enabled Primary preference and an enabled mirror. [Companion bridge](bridge.md#profile-status-sharing) · [VPN runtime](vpn-runtime.md) · [Automatic Activation](app.md#automatic-activation)

<a id="业务写入边界"></a>

## Record changes by operation

- **Companion setup and installation.** With `PENDING` saved, a successful Primary handshake can request setup once per process. An empty failure list on the current attachment confirms installation and records `DONE` if the intent is still `PENDING`. A failed or uncertain setup leaves the intent available for retry. Network and Maintenance can request setup on the current ready session after saving `PENDING`. A live connection also confirms installation, and ordinary disconnect leaves the saved observation in place. Removing Companion saves `MANUAL_ONLY` before the Daemon request. Confirmed removal saves `companionInstalled=false` and changes `HOME` to `OFF` in the same write. It preserves `OVERLAY`. Primary ignores the session present at removal. A new authenticated session confirms installation even if Primary observes no intermediate disconnect. Reconnection leaves Home off. [Handshake and setup](app.md#daemon-握手与-companion-设置)
- **Dock opening mode.** Primary saves the user's mode separately from the connection and setup intent. Selecting `HOME` requires confirmed Companion installation, and the bridge checks the saved mode and installation record before opening Dock. `OVERLAY` controls the Managed Profile's floating button. Android owns the overlay grant. [Dock entry points](ui.md#open-dock)
- **VPN.** Primary reconciles local policy from the saved `vpnWanted` value. Companion combines the live preference snapshot with core readiness and Android VPN policy in Main User to determine whether to run its forwarding service. Companion publishes a TUN descriptor and token directly to Primary through the [Companion connection](bridge.md#preference-sync-and-vpn-forwarding). [VPN runtime](vpn-runtime.md)
- **Display density.** Primary saves the baseline, target, and trial before `display.try`. Confirmation clears the trial and keeps the target. Successful cancellation clears the target and trial. If Daemon may have applied the trial or cancellation fails, Primary keeps the recorded target and trial. An apply failure that rules out execution clears them. Daemon owns the ten-second restoration timer and rolls back an open trial on exit. [Daemon display operations](daemon.md#display-tasks-and-device-operations)
- **Catalogue and file installs.** `PrimaryCatalogue` records a package in `mdmScope` before writing its catalogue row and clears it after successful row deletion. A registration failure that rules out execution removes an entry added for that attempt. `MainUserApps` saves an install claim before dispatching a Main User file install. A receipt matching the claimed package name and version code adds the package to `managedApps` and clears that claim. A mismatch leaves the claim pending. A failure that rules out execution restores the claims that preceded the attempt. An uncertain outcome keeps the new claim. During refresh, a matching installed package and version in Main User confirms the claim even if the catalogue row is absent. Uninstall clears that package's managed install and claims after success or confirmed absence. The catalogue sync keep set and Outside Apps list use the package names in `managedApps`, `mdmScope`, and `installClaims`. Primary trims, removes empty values, deduplicates, and sorts app list blocklist entries before saving. [Installation](installation.md) · [Catalogue implementation](mdm.md)
- **Update.** Primary saves the candidate's product version, Android version code and APK digest before `update.install`. `UpdateState.awaitingConfirmation` is derived from `INSTALLING` and `INSTALLED`. Both phases prevent a new request from replacing the target. A receipt matching the Android version code and APK digest moves `INSTALLING` to `INSTALLED`. From `INSTALLING`, `INSTALLED` or `FAILED`, `UpdateRecovery` records `COMPLETE` when the running product version matches `targetProductVersion` and the installed APK matches `targetVersionCode` and `targetMd5`. With a start time, an unconfirmed `INSTALLING` or `INSTALLED` record settles to `FAILED` once the 600-second install window plus 60 seconds have elapsed. [Installation and update](installation.md)
- **Logs.** Primary saves `logFilter` for the log screen and exported log text. Log contents live in a separate shared buffer. [Log capture and reads](app.md#primary-log-capture-and-reads)

<a id="daemon-派生状态"></a>

## Daemon runtime state

| State | Source and lifetime |
| --- | --- |
| `targetUserId`, `mode` | Fixed by startup arguments. Daemon validates the target against Android's Managed Profile list and the work profile pointer. |
| `session`, `companionSession` | Populated by each App's Bridge attachment and cleared on detach. |
| `packages`, `installer` | Built from the Primary session's package service references and cleared when that session detaches. |
| `mainScope` | Holds Main User resources. The first Primary attachment creates the Ensure engine for the instance. |
| `mainScope.ensureEngine.policy` | The last `system.policy` payload. The Ensure engine can apply it when Main User has `app.tekit` installed. |
| `mainScope.display` | Companion attachment and `display.baseline(measure=true)` use the same display router. It retains the first successful measurement for the lifetime of the Daemon instance. |
| `cgroupDetached`, `lastError` | The cgroup detach result and most recent recorded failure, reported by `system.status`. |

After a restart, Daemon rebuilds its sessions, policy, and display baseline from attachments, policy submissions, and measurements. Companion setup, Companion removal, and Managed Profile deletion each produce their own result. Removal and deletion confirmation failures can also update `lastError`. The separate `Settings.Global.tekit_companion_setup_journal` records temporary Main User changes for recovery by the next `companion.setup` before it starts new work. [Daemon state and recovery](daemon.md#companion-setup-and-recovery)
