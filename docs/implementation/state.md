# state

Implementation contract for the App's persisted product state, its codec and store, and the state
the daemon keeps only in memory. The state owner is `AppState`; the daemon never reads the file.
`AppState` is the Primary's product record and is not a protocol DTO: no RPC accepts or returns it
([protocol.md](protocol.md)). Platform state formats and asynchronous effects are in
[`primitives/05-state.md`](../primitives/05-state.md).

Code: [`AppState.kt`](../../app/src/main/kotlin/app/tekit/state/AppState.kt),
[`AppStateCodec.kt`](../../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt),
[`AppStateStore.kt`](../../app/src/main/kotlin/app/tekit/state/AppStateStore.kt),
[`InstallerAppConfig.kt`](../../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt),
[`ProductRuntime.kt`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt),
[`DaemonRuntime.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
[`MainScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt),
[`companion/CompanionSetupRecovery.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupRecovery.kt).
Wire DTO shapes are in [protocol.md](protocol.md); the install/update records are used by
[installation.md](installation.md).

## File and writers

- Path: device-protected `files/app-state.json` (`createDeviceProtectedStorageContext().filesDir`).
  Backups are in `files/backup/`.
- Only the App's main process (`Application.getProcessName() == packageName`) constructs and starts
  the runtime. Child processes return from `TekitApplication.onCreate` before the runtime is built.
- The Primary opens the store once at `ProductRuntime.start`, captures `exists()` before the first
  load, loads or seeds the record, publishes an immutable snapshot, and persists every state
  change. `loadOrSeed` writes the fresh `PENDING` record when the file is missing, before the
  initial snapshot and before the installer appConfig can write the record; an existing record is
  loaded unchanged.
- A non-owning role (`COMPANION`, `UNSUPPORTED`) builds `AppState()` in memory, publishes it, and
  writes no product file. It does not read `app-state.json`; its `Snapshot.state` starts at the
  defaults and changes only through its own runtime updates.
- The daemon keeps no product state file. Its in-memory derived state and its bounded operation
  journal are described below.
- The installer `appConfig` is decoded by the App; the bootstrap helper passes the payload through
  unchanged.

## Schema: `AppState`, version 3

`AppStateCodec.CURRENT_VERSION = 3`. The default record is the value of the default constructor:

| Field | Type | Default | Meaning |
| --- | --- | --- | --- |
| `version` | `Int` | `3` | Codec version; must equal `CURRENT_VERSION` to encode |
| `config` | `AppConfig` | defaults | User intent; `toDevicePolicy` derives the daemon policy |
| `companionSetupIntent` | `CompanionSetupIntent` | `DONE` | Whether the main Companion setup is owed; a fresh record is seeded `PENDING` |
| `vpnWanted` | `Boolean` | `true` | Primary VPN master intent; only the Network page switch outranks it |
| `managedApps` | `List<String>` | `[]` | Packages installed through the managed install path |
| `mdmScope` | `List<String>` | `[]` | Packages tekit has written a catalogue row for |
| `installClaims` | `List<InstallClaim>` | `[]` | Installs whose result is unknown |
| `appListBlocklist` | `List<String>` | `[]` | Packages held out of application-list changes |
| `display` | `DisplayState` | defaults | Density baseline, target and open trial |
| `update` | `UpdateState` | defaults | Self-update crash-recovery record |
| `logFilter` | `LogFilter` | defaults | Last log-page filter |

`CompanionSetupIntent` is `PENDING`, `DONE` or `REMOVED`. `PENDING` records that a main Companion
setup is owed; the Primary requests `companion.setup` once per process after a successful handshake
([app.md](app.md)). `DONE` records a completed setup; an external removal is not re-created
automatically. `REMOVED` records a user-removed main side and is written before `companion.remove`
is called. The explicit Maintenance retry works from every recorded intent (PENDING retry, REMOVED
restore, DONE repair) and records `PENDING`; it then goes through the handshake's policy and
permission precondition, and setup is requested only by that handshake. `update.install` does not
change the intent.

`AppConfig`:

| Field | Type | Default |
| --- | --- | --- |
| `blockTelemetry` | `Boolean` | `true` |
| `useLocalPolicy` | `Boolean` | `true` |
| `localPolicy` | `LocalPolicyConfig` | all five switches `true` |
| `usbDebugging` | `Boolean` | `false` |
| `allowDocumentsUi` | `Boolean` | `false` |
| `allowBluetooth` | `Boolean` | `false` |
| `alwaysRunApps` | `List<String>` | `[]` |
| `autoActivation` | `Boolean` | `true` |
| `findProcess` | `Boolean` | `false` |
| `logCollect` | `LogCollectConfig` | below |

`autoActivation` defaults to `true` and is the product intent owned by the Primary's configuration;
the Status page edits it through `updateConfig` only with a connected daemon. The daemon's main
ensure writes the main-user `Settings.Global` mirror from the derived policy, and the Companion
reads only that mirror. The mirror is a delivery of product state, not product state: a missing,
`0` or unrecognised value is disabled, and only `1` enables automatic activation.

`LocalPolicyConfig` fields: `teaManage`, `userStrategy`, `devStrategy`, `wobSite`, `appSite` (all
`Boolean`, default `true`). `LogCollectConfig`: `enabled = false`, `bootTrigger = false`,
`keywords = []`, `presets = []`, `windows = {}`, `bufferMegabytes = 64`. `LogWindow`: `before: Int? =
1000`, `after = 500`; `MAX_BEFORE = 10000`; map keys are trigger names, a trigger without an entry
uses the default. `LogFilter`: `sources: Set<LogSource> = {LOGCAT, DMESG}`, `levels: Set<LogLevel> =
{}`, `keywords: List<String> = []`; `LogSource` is `LOGCAT`/`DMESG`; `LogLevel` is `VERBOSE`,
`DEBUG`, `INFO`, `WARN`, `ERROR`, `FATAL`; empty levels/keywords place no condition.

`InstallClaim(packageName, versionCode, claimedAt: Long)` records an install intent.
`DisplayState(baseDensity: Int? = null, targetDensity: Int? = null, trial: DisplayTrialState? =
null)` and `DisplayTrialState(density: Int, startedAt: Long)` record the density surface.
`UpdateState(phase: UpdatePhase = IDLE, targetVersionCode = 0, targetMd5 = "", startedAt = 0,
detail: String? = null)` is the update recovery record.

`AppConfig.toDevicePolicy(vpnEnabled)` maps `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`,
`autoActivation`, `alwaysRunApps` and the supplied `vpnEnabled` into `DevicePolicy`. Telemetry, local
policy, process lookup and log collection stay in the App. The daemon receives the policy only
through `system.policy`; a restart relies on the App's attach/policy push.

## Codec

`AppStateCodec` uses a strict Kotlin JSON configuration: `encodeDefaults = true`, `explicitNulls =
true`, `ignoreUnknownKeys = false`, `isLenient = false`.

- `decode(text)` reads the envelope version, runs the upgrade chain one version at a time, then
  strictly decodes `AppState`. Malformed JSON, a non-object record, a missing/non-integer version, a
  version newer than `CURRENT_VERSION`, an upgrade gap, or an upgrade step that produces the wrong
  version is `IllegalArgumentException`.
- Absent fields with a declared default take the default; required fields must be present. A
  version 3 record without `companionSetupIntent` therefore decodes as `DONE`.
- `encode(state)` refuses a record whose `version` differs from `CURRENT_VERSION`.
- The upgrades are `1 -> 2` and `2 -> 3`. `1 -> 2` removes
  `logCollect.postTriggerSeconds` and `logCollect.retentionDays` from the config and writes
  `version` `2`; `2 -> 3` injects `companionSetupIntent: DONE` and writes `version` `3`. A version
  1 record runs both steps and ends `DONE`.
- `versionOf(text)` reads only the envelope version and is used by the store to name the backup of
  an upgraded record.

`InstallerAppConfig.decode(encoded)` decodes standard (not URL-safe) Base64 with `NO_WRAP`, then
strictly decodes `AppConfig` JSON. The version 1 log-duration fields are accepted and dropped, so an
installer payload written for that shape applies. A malformed payload is `IllegalArgumentException`
and is logged and ignored by the caller. `shouldApply(stateExistedAtStart, alreadyApplied)` is
`!stateExistedAtStart && !alreadyApplied`: the Primary applies the payload only when the record did
not exist at process start and at most once per process; a non-owning runtime updates only its
runtime state. The payload replaces the whole `config` object; absent `AppConfig` fields take
defaults.

## Store

`AppStateStore` owns one file with `java.io`/`java.nio.file` only. One lock per instance serializes
`load`, `save` and `update` (read-modify-write).

- `exists()` is called before the first load to distinguish a fresh install from an existing record.
- `load()`: a missing file returns `AppState()`; a record with a bad/absent envelope or a failed
  decode is moved to `backup/app-state.json.corrupt-<epochMs>` (with an `-<n>` suffix on a name
  clash) and defaults are returned; a file read failure throws. A record older than
  `CURRENT_VERSION` is upgraded, its original is moved to
  `backup/app-state.json.v<sourceVersion>`, and the upgraded record is saved. A record newer than
  the codec is rejected as unreadable and quarantined.
- `loadOrSeed(initial)`: when the file is missing, writes and returns `initial`; otherwise loads the
  record. When the existing file was quarantined as unreadable, its decoded default (`AppState()`,
  with `DONE`) is written back so a later start does not read the missing file as a fresh install.
  The Primary start uses this with the fresh `PENDING` record.
- `save(state)` writes `<file>.tmp`, `fsync`s it, and atomically renames it over the record
  (`ATOMIC_MOVE`, `REPLACE_EXISTING`); a failed write removes the temp file.
- `update(block)` loads, applies `block`, saves, and returns the saved record.
- `ProductRuntime` wraps every state change in a state lock, publishes a new `Snapshot`, refreshes
  the VPN config snapshot, and pushes the derived policy to the attached daemon when the actor can
  push policy.

## Primary product runtime

`ProductRuntime` owns `stores`, `Snapshot`, `snapshotFlow`, `logs` and the daemon session. Its
published snapshot carries `state`, `daemonConnected`, `daemonStatus`, `permissions`, `statusText`,
`lastError`, and the last messages for install, update, companion removal, managed-profile deletion
and application-list sync.

- `start()` for the Primary captures `exists()`, loads or seeds off the main thread through
  `CompanionSetupTrigger.loadOrSeedFreshInstall` (a missing file is written as `PENDING` before the
  initial snapshot), sets `vpnWanted` from the record, publishes the initial snapshot and `VpnConfig`,
  marks `configLoaded`, registers the daemon listener, recovers an open update record and waits for
  log storage.
- `companionSetupIntent` transitions: a fresh seed is `PENDING`; an empty `companion.setup` failure
  list changes `PENDING` to `DONE`; a failed or uncertain call leaves `PENDING`; `removeCompanion`
  writes `REMOVED` before the daemon call and keeps it for every outcome; the explicit
  `retryCompanionSetup` writes `PENDING` and clears the process one-shot from any intent, then joins
  an active handshake and runs one when needed; setup is requested only after the handshake's policy
  push and permission read succeed; `updateSelf` leaves the intent unchanged. The setup trigger is
  `PRIMARY` + `PENDING` + a successful handshake + no request yet in this process.
- The Primary persists state before or around each product action and publishes an immutable
  snapshot after each write; UI reads `snapshotFlow`.
- A non-owning role's `start()` publishes the runtime default `AppState` and registers the daemon
  listener. It creates no log buffer and runs no update recovery. It constructs `AppStateStore`,
  `DaemonClient`, the companion TUN/owner channels and the startup tracks; the store file is not
  read or written.
- `vpnWanted` changes only through the Primary's Network switch path (`startVpn`/`disableVpn`),
  which persists it after the daemon accepts the policy and the one-shot restore result. The core
  startup watch reads the in-memory value; the Companion reads the main user's
  `always_on_vpn_app` instead.
- `display` transitions are `trialStarted(base, target, startedAt)` (written before `display.try`),
  `trialConfirmed(target)` and `trialCleared()`. The daemon owns the ten-second timer and exit-hook
  rollback; the App persists the trial record and has no automatic startup recovery pass.
- `update` is written before `update.install` and settled by `UpdateRecovery` from the managed
  installed version; `INSTALLED` becomes `COMPLETE`, a success that lands after `FAILED` turns it back
  to `COMPLETE`, and an `INSTALLING` record stays open for `SelfUpdate.TOTAL_TIMEOUT_MS + 60 s`.
- `installClaims` are written before the catalogue row and cleared on a definite result; a possibly
  executed failure keeps the claim and `mdmScope`. `mdmScope` stays on an install failure because the
  row was written. The application-list keep set is `managedApps + mdmScope + installClaims`.
- `logFilter` is persisted by the log page; the log buffer itself is a separate shared-storage file.
- `appListBlocklist` is normalized (trimmed, non-empty, distinct, sorted) before persistence.

## Daemon in-memory state

The daemon is a live process with no product file. Its state is reconstructed from the process
arguments, the attached sessions, provider objects and Ensure passes:

| State | Source / lifetime |
| --- | --- |
| `targetUserId`, `mode` | `DaemonMain boot <userId>` or `DaemonMain daemon <userId>`; target validated as a managed profile. Fixed for the instance. |
| `session`, `companionSession` | Bridge attach replies; each cleared on its bridge death. Companion session does not replace the primary. |
| `packages`, `installer` | Bound to the primary `AppSession` for the daemon target; cleared with that session. |
| `mainScope` | Fixed user-0 resources created at start: `SettingsStore`, `DisplayDensity(user 0)`, `AppOps`, `HelperPolicyStore`; `packages`/`installer` are published from the primary session; `ensureEngine` exists after the primary attaches; `baseline` is measured once. |
| `mainScope.ensureEngine.policy` | Last `system.policy` payload; no default policy is applied before the first push. Passes are in memory. The engine's gate is the main `app.tekit` package; no pass writes while it is absent. |
| `mainScope.baseline` | Display density measured once at companion attach or on the first `display.baseline(measure=true)`. |
| `cgroupDetached` | Best-effort result of the cgroup move at start; reported by `system.status`. |
| `lastError` | Most recent unexpected handler failure, startup-step failure, restart failure or removal cleanup failure; reported by `system.status`. |
| `companionTun` | One held TUN descriptor and token from the companion; replaced/withdrawn/closed as in [bridge.md](bridge.md). |
| `CompanionSetup` / `CompanionRemove` / `ManagedProfileDelete` reports | Built per call; failure lists returned in the result; post-reply failures go to `lastError`. |
| Setup operation journal | `Settings.Global.tekit_companion_setup_journal` in the main-user settings scope; written before the setup protection/DNS window and cleared after its restores succeed. Transient operation recovery, not product state. |

A daemon restart loses `EnsureEngine.policy`, `baseline`, `lastError`, the TUN and both sessions; the
App's next handshake pushes the policy and permissions again. A daemon instance does not persist its
Ensure policy, display baseline or sessions. The setup operation journal is the one persisted
operation record: it lives in the main-user system settings, is recovered by the next
`companion.setup` before a new capture, and is not read at daemon start. The daemon still keeps no
product file.

## Upgrade notes

- Any `AppState` shape change bumps `AppStateCodec.CURRENT_VERSION` and adds an upgrade step for the
  immediately preceding version; `encode` refuses a mismatched version, and a new step must produce
  exactly the next version. There is no compatibility default for a removed field.
- A new field is required unless it declares a Kotlin default. Records without a default fail
  decoding and are quarantined as corrupt; add the upgrade step in the same change.
- `AppStateStore` moves upgrade originals to `backup/app-state.json.v<sourceVersion>` and records
  the codec cannot read to `backup/app-state.json.corrupt-<epochMs>`; do not change these names
  without a migration step for the backup consumers (the backup directory is diagnostic only).
- The daemon's in-memory state is rebuilt from the App and system services. A new daemon-side value
  that must survive a daemon restart belongs in the App's state and must be pushed or read through an
  explicit contract, not written by the daemon. The setup journal is operation recovery for the
  main-user window and stays a daemon-written main-settings record; it is not product state.
- The setup intent has a safe default: the constructor default and the version 2 upgrade inject
  `DONE`, while a missing file is seeded `PENDING` by the Primary start. A new intent value must
  update the version 3 codec/upgrade defaults, the Maintenance retry table and the App trigger.
- `InstallerAppConfig` accepts the version 1 log-duration keys; keep that filter when changing
  `LogCollectConfig` so installer payloads of either shape apply.
- The Companion and Unsupported never persist product state. `Settings.Global` mirrors written by the main-scope
  Ensure engine are device state, not product state; the auto-activation mirror is the main-user
  delivery of the Primary's `autoActivation` intent and only `1` enables. Mirrors are read by
  activation and removed by the two removal operations (see [removal.md](removal.md)).

## Code paths

| Path | Role |
| --- | --- |
| `app/.../state/AppState.kt` | Schema and defaults; `toDevicePolicy` |
| `app/.../state/AppStateCodec.kt` | Strict codec, version checks, upgrade map |
| `app/.../state/AppStateStore.kt` | File I/O, backups, atomic save, update lock |
| `app/.../state/InstallerAppConfig.kt` | Base64/config decode and apply gate |
| `app/.../ProductRuntime.kt` | Snapshot, state changes, logs, handshake, per-feature state |
| `app/.../DisplayTrial.kt` | Display trial transitions and recovery decisions |
| `app/.../SelfUpdate.kt` | Update state transitions and recovery |
| `app/.../logs/LogText.kt`, `logs/LogBlock.kt` | `LogFilter`, `LogSource`, `LogLevel` |
| `daemon/.../DaemonRuntime.kt`, `MainScope.kt` | Daemon memory state; main-scope resources and the setup gate |
| `daemon/.../companion/CompanionSetupRecovery.kt` | Setup operation journal key and codec (not product state) |
