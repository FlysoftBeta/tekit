# state

Implementation contract for the App's persisted product state, its codec and store, and the state
the daemon keeps only in memory. The state owner is `AppState`; the daemon never reads the file.
Platform state formats and asynchronous effects are in
[`primitives/05-state.md`](../primitives/05-state.md).

Code: [`AppState.kt`](../../app/src/main/kotlin/app/tekit/state/AppState.kt),
[`AppStateCodec.kt`](../../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt),
[`AppStateStore.kt`](../../app/src/main/kotlin/app/tekit/state/AppStateStore.kt),
[`InstallerAppConfig.kt`](../../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt),
[`ProductRuntime.kt`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt),
[`DaemonRuntime.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
[`MainScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt). Wire DTO shapes are in
[protocol.md](protocol.md); the install/update records are used by [installation.md](installation.md).

## File and writers

- Path: device-protected `files/app-state.json` (`createDeviceProtectedStorageContext().filesDir`).
  Backups are in `files/backup/`.
- Only the App's main process (`Application.getProcessName() == packageName`) constructs and starts
  the runtime. Child processes return from `TekitApplication.onCreate` before the runtime is built.
- The Primary opens the store once at `ProductRuntime.start`, captures `exists()` before the first
  load, loads the record, publishes an immutable snapshot, and persists every state change.
- A non-owning role (`COMPANION`, `UNSUPPORTED`) builds `AppState()` in memory, publishes it, and
  writes no product file. It does not read `app-state.json`; its `Snapshot.state` starts at the
  defaults and changes only through its own runtime updates.
- The daemon keeps no product state file. Its in-memory derived state is described below.
- The installer `appConfig` is decoded by the App; the bootstrap helper passes the payload through
  unchanged.

## Schema: `AppState`, version 2

`AppStateCodec.CURRENT_VERSION = 2`. The default record is the value of the default constructor:

| Field | Type | Default | Meaning |
| --- | --- | --- | --- |
| `version` | `Int` | `2` | Codec version; must equal `CURRENT_VERSION` to encode |
| `config` | `AppConfig` | defaults | User intent; `toDevicePolicy` derives the daemon policy |
| `vpnWanted` | `Boolean` | `true` | Primary VPN master intent; only the Network page switch outranks it |
| `managedApps` | `List<String>` | `[]` | Packages installed through the managed install path |
| `mdmScope` | `List<String>` | `[]` | Packages tekit has written a catalogue row for |
| `installClaims` | `List<InstallClaim>` | `[]` | Installs whose result is unknown |
| `appListBlocklist` | `List<String>` | `[]` | Packages held out of application-list changes |
| `display` | `DisplayState` | defaults | Density baseline, target and open trial |
| `update` | `UpdateState` | defaults | Self-update crash-recovery record |
| `logFilter` | `LogFilter` | defaults | Last log-page filter |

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
| `aiKey` | `AiKeyConfig` | `ignoreSeconds=2`, `unlockMinSeconds=60`, `unlockMaxSeconds=600` |
| `assistantEnabled` | `Boolean` | `true` |
| `aiKeyToast` | `Boolean` | `true` |

`LocalPolicyConfig` fields: `teaManage`, `userStrategy`, `devStrategy`, `wobSite`, `appSite` (all
`Boolean`, default `true`). `AiKeyConfig` holds the AI-key hold thresholds in seconds:
`ignoreSeconds` is the ignore edge, `[unlockMinSeconds, unlockMaxSeconds]` is the unlock range, and
a hold outside that range locks the assistant. `LogCollectConfig`: `enabled = false`, `bootTrigger = false`,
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
`autoActivation`, `alwaysRunApps`, `assistantEnabled` and the supplied `vpnEnabled` into
`DevicePolicy`. Telemetry, local policy, the AI-key thresholds, the toast switch, process lookup and
log collection stay in the App. The daemon receives the policy only
through `system.policy`; a restart relies on the App's attach/policy push.

## Codec

`AppStateCodec` uses a strict Kotlin JSON configuration: `encodeDefaults = true`, `explicitNulls =
true`, `ignoreUnknownKeys = false`, `isLenient = false`.

- `decode(text)` reads the envelope version, runs the upgrade chain one version at a time, then
  strictly decodes `AppState`. Malformed JSON, a non-object record, a missing/non-integer version, a
  version newer than `CURRENT_VERSION`, an upgrade gap, or an upgrade step that produces the wrong
  version is `IllegalArgumentException`.
- Absent fields with a declared default take the default; required fields must be present.
- `encode(state)` refuses a record whose `version` differs from `CURRENT_VERSION`.
- The only upgrade is `1 -> 2`: it removes `logCollect.postTriggerSeconds` and
  `logCollect.retentionDays` from the config and writes `version` `2`.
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

- `start()` for the Primary captures `exists()`, loads off the main thread, sets `vpnWanted` from the
  record, publishes the initial snapshot and `VpnConfig`, marks `configLoaded`, registers the daemon
  listener, recovers an open update record and waits for log storage.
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
| `mainScope.ensureEngine.policy` | Last `system.policy` payload; no default policy is applied before the first push. Passes are in memory. |
| `mainScope.baseline` | Display density measured once at companion attach or on the first `display.baseline(measure=true)`. |
| `selfRegistered` | Set when the companion-attach self-registration asserts the main-user row. |
| `cgroupDetached` | Best-effort result of the cgroup move at start; reported by `system.status`. |
| `lastError` | Most recent unexpected handler failure, startup-step failure, restart failure or removal cleanup failure; reported by `system.status`. |
| `companionTun` | One held TUN descriptor and token from the companion; replaced/withdrawn/closed as in [bridge.md](bridge.md). |
| `CompanionRemove` / `ManagedProfileDelete` reports | Built per call; failure lists returned in the result; post-reply failures go to `lastError`. |

A daemon restart loses `EnsureEngine.policy`, `baseline`, `selfRegistered`, `lastError`, the TUN and
both sessions; the App's next handshake pushes the policy and permissions again and the companion
attach re-runs self registration. A daemon instance does not persist its Ensure policy, display
baseline or sessions.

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
  explicit contract, not written by the daemon.
- `InstallerAppConfig` accepts the version 1 log-duration keys; keep that filter when changing
  `LogCollectConfig` so installer payloads of either shape apply.
- The Companion and Unsupported never persist product state. `Settings.Global` mirrors written by the main-scope
  Ensure engine are device state, not product state; they are read by activation and removed by the
  two removal operations (see [removal.md](removal.md)).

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
| `daemon/.../DaemonRuntime.kt`, `MainScope.kt` | Daemon memory state; main-scope resources |
