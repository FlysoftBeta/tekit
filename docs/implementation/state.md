# Product state and persistence

Primary owns the product record in the Managed Profile. [`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) serializes saves and publishes them through [`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) as the `state` in a [`PrimarySnapshot`](../../app/src/main/kotlin/app/tekit/primary/PrimarySnapshot.kt). Daemon receives device policy over RPC. Companion receives two saved preferences through the [Companion connection](bridge.md#profile-status-sharing). See [App startup and role checks](app.md#runtime-selection-and-authority).

<a id="记录与恢复"></a>

## Record loading and saves

[`AppStateStore`](../../app/src/main/kotlin/app/tekit/state/AppStateStore.kt) serializes loading, seeding, and updating `app-state.json` in Primary's device-protected `files/` directory. At startup [`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) determines [installer configuration eligibility](#installer-configuration) from the same read that loads the product record. If the file is missing, Primary creates the record with `companionSetupIntent=PENDING` and saves it before publication. An existing record must decode successfully. Primary reports read and decode failures, preserves the source file, and leaves the record unready for that process. For an invalid record, Settings identifies the file and explains that the original is preserved. The error omits parser output, which can include saved values.

Successful initial loading enables product writes, publication of the saved VPN intent, and policy submission to Daemon. Each update loads the committed record and requires it to be present and decodable. The store writes the new record as UTF-8 to `app-state.json.tmp`, calls `fsync` on the file, and replaces the destination using `ATOMIC_MOVE` and `REPLACE_EXISTING`. An I/O failure during that write attempts to remove the temporary file and reports the error. Primary publishes the saved state only after the store succeeds.

<a id="产品记录-schema-3"></a>

## Schema 3

[`AppState`](../../app/src/main/kotlin/app/tekit/state/AppState.kt) is the persisted record.

| Field | Type | Default and meaning |
| --- | --- | --- |
| `version` | `Int` | Required JSON integer. The current value is `3`. |
| `config` | `AppConfig` | Required object. A saved record must contain `autoActivation`. See [Configuration](#configuration) for fresh-install defaults. |
| `companionSetupIntent` | `CompanionSetupIntent` | `DONE` on decode if omitted. A new record is seeded with `PENDING`. The other value is `MANUAL_ONLY`. |
| `vpnWanted` | `Boolean` | Required. A fresh install saves `true` for Primary's Network switch. |
| `managedApps` | `List<String>` | `[]`. Package names for confirmed Main User file installs. |
| `mdmScope` | `List<String>` | `[]`. Package names tracked by Main User catalogue registration. |
| `installClaims` | `List<InstallClaim>` | `[]`. An unresolved Main User file install records `packageName: String`, `versionCode: Int`, and `claimedAt: Long`. |
| `appListBlocklist` | `List<String>` | `[]`. Package names excluded by default from proposed catalogue changes. |
| `display` | `DisplayState` | `baseDensity: Int?`, `targetDensity: Int?`, and `trial: DisplayTrialState?` default to `null`. A trial contains `density: Int` and `startedAt: Long`. |
| `update` | `UpdateState` | `phase: UpdatePhase` defaults to `IDLE`, `targetVersionCode: Int` to `0`, `targetMd5: String` to `""`, `startedAt: Long` to `0`, and `detail: String?` to `null`. |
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

`AppConfig.toDevicePolicy()` projects `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `autoActivation`, and `alwaysRunApps`. The app uses the telemetry, local policy, process lookup, and log collection settings. `PrimaryDaemonSession` submits policy during the handshake and when a save changes the projected policy on a ready session. It serializes these submissions and reads the latest saved policy while holding the policy lock. A change to `logCollect` schedules a separate refresh in `PrimaryLogs`.

<a id="编解码与升级"></a>

### Installer configuration

Bootstrap transports the installer payload in the `app.tekit.installer.APP_CONFIG` extra as unwrapped standard Base64. [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) reads the extra only when the [startup request](protocol.md#bootstrap-回执) matches its Android user ID and installed version code. Primary waits for initial loading. It considers the payload only when this process created the record and has yet to save an installer configuration or user configuration edit. An existing record with the default values counts as an existing installation.

[`InstallerAppConfig`](../../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt) validates the Base64, UTF-8, and strict `AppConfig` JSON. An absent or empty payload leaves the current configuration in use. Primary logs invalid input and ignores the whole payload. A valid payload replaces `config` in the current record. Primary fills in omitted installer fields from `AppConfig` defaults before writing the complete record.

Primary marks the installer configuration as applied after the save and publication succeed. Installer settings use the same [configuration](#configuration) change checks as edits in Settings. If the record fails to load or the configuration fails to save, Primary reports a preparation error and withholds the [startup receipt](bootstrap-helper.md#primary-就绪) for that request. A save failure leaves the published record in use. A new request can retry the save in the same process while the configuration remains eligible.

<a id="已共享偏好的读取"></a>
<a id="shared-preference-record"></a>

## Shared preferences

[`SharedPrimaryPreferences`](../../app/src/main/kotlin/app/tekit/state/SharedPrimaryPreferences.kt) is the projection of `config.autoActivation` and `vpnWanted`. `IPrimaryBridge.sync()` and `readPreferences()` read the validated `AppState` published by `PrimaryRuntime`. The bridge supplies values once the store has successfully loaded the record. Only the store can seed or upgrade a record.

Primary's product record is the only source of these preferences. Companion exposes each successful sync on the current connection as `livePrimaryPreferences`, an in-memory value that is `null` while the connection is unavailable. The preference display, automatic Activation, VPN forwarding and Dock eligibility depend on that live value. Android's persisted URI permission lets Companion reopen the bridge, and Android's VPN policy records Main User's local configuration. Companion uses the attempt and boot suppression markers to skip repeated or suppressed automatic attempts. The Main User Ensure engine in Daemon writes `Settings.Global.tekit_auto_activation_enabled`, which can veto an automatic attempt. An attempt requires both a live, enabled Primary preference and an enabled mirror. [Companion bridge](bridge.md#profile-status-sharing) · [VPN runtime](vpn-runtime.md) · [Automatic Activation](app.md#automatic-activation)

<a id="业务写入边界"></a>

## Record changes by operation

- **Companion setup.** With `PENDING` saved, a successful Primary handshake can request setup once per process. An empty failure list on the current attachment allows Primary to save `DONE`. Failure or an uncertain outcome leaves `PENDING`. Removing Companion saves `MANUAL_ONLY` before the Daemon request. A Maintenance retry accepts any saved intent, writes `PENDING` and uses the current ready session. Self-update preserves the intent. [Handshake and setup](app.md#daemon-握手与-companion-设置)
- **VPN.** Primary reconciles local policy from the saved `vpnWanted` value. Companion combines the live preference snapshot with core readiness and Android VPN policy in Main User to determine whether to run its forwarding service. Companion publishes a TUN descriptor and token directly to Primary through the [Companion connection](bridge.md#preference-sync-and-vpn-forwarding). [VPN runtime](vpn-runtime.md)
- **Display density.** Primary saves the baseline, target, and trial before `display.try`. Confirmation clears the trial and keeps the target. Successful cancellation clears the target and trial. If Daemon may have applied the trial or cancellation fails, Primary keeps the recorded target and trial. An apply failure that rules out execution clears them. Daemon owns the ten-second restoration timer and rolls back an open trial on exit. [Daemon display operations](daemon.md#display-tasks-and-device-operations)
- **Catalogue and file installs.** Primary records a package in `mdmScope` before writing its catalogue row and clears it after successful row deletion. A registration failure that rules out execution removes an entry added for that attempt. Primary saves an install claim before dispatching a Main User file install. Success adds the package to `managedApps` and clears that claim. A failure that rules out execution restores the claims that preceded the attempt. An uncertain outcome keeps the new claim. Catalogue refresh confirms claims whose package name and actual installed version match in Main User. Uninstall clears that package's managed install and claims after success or confirmed absence. The catalogue sync keep set and Primary's Main User app list use the package names in `managedApps`, `mdmScope`, and `installClaims`. Primary trims, removes empty values, deduplicates, and sorts app list blocklist entries before saving. [Installation](installation.md) · [Catalogue implementation](mdm.md)
- **Update.** Primary saves the update record before `update.install`. `UpdateRecovery` settles `INSTALLED` to `COMPLETE` using the Daemon receipt. For `INSTALLING` or `FAILED`, Primary accepts a newer installed version or the target version with a base APK digest matching `targetMd5`. An `INSTALLING` record with a start time can settle to `FAILED` once the grace period of `SelfUpdate.TOTAL_TIMEOUT_MS + 60 s` expires and the target is unconfirmed. [Installation and update](installation.md)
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
| `mainScope.baseline` | The first successful baseline measurement, triggered by Companion attachment or a `display.baseline(measure=true)` request. |
| `cgroupDetached`, `lastError` | The cgroup detach result and most recent recorded failure, reported by `system.status`. |

After a restart, Daemon rebuilds its sessions, policy, and display baseline from attachments, policy submissions, and measurements. Companion setup, Companion removal, and Managed Profile deletion each produce their own result. Removal and deletion confirmation failures can also update `lastError`. The separate `Settings.Global.tekit_companion_setup_journal` records temporary Main User changes for recovery by the next `companion.setup` before it starts new work. [Daemon state and recovery](daemon.md#companion-setup-and-recovery)
