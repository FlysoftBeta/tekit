# App implementation

Primary owns the product record and the main UX in the selected Managed Profile. Companion runs in Main User and handles automatic Activation, the Assistant entry, VPN forwarding and read-only access to shared preferences. The [architecture](../architecture/README.md) describes how the two roles and Daemon fit together. See the [glossary](../glossary.md) for role, policy and state terminology.

<a id="进程与角色"></a>

## Runtime selection and authority

[`TekitApplication.onCreate`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) starts [`ManagementChanges`](../../app/src/main/kotlin/app/tekit/ManagementChanges.kt) once in the main process, then asks [`ManagementAuthority`](../../app/src/main/kotlin/app/tekit/ManagementAuthority.kt) to select the local role. Android must report tekit as the only package for the process UID. On Android 11 and later, `UserManager.isManagedProfile` must agree with the role. If an identity or policy check fails, the process reports `UNSUPPORTED` and leaves VPN mode disabled.

For a supported role, the app publishes one runtime before starting it. The runtime installs its [connection endpoint](bridge.md#grant-and-endpoint-exchange) for the local VPN service and starts monitoring the peer before starting its other services. Product windows require the current role to match the assembled runtime.

| Placement | Runtime | Startup |
| --- | --- | --- |
| Managed Profile selected by the [work profile pointer](protocol.md#工作资料指针), in Main User's profile group, with Primary management authority | [`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) (`PRIMARY`) | Loads the product record, serves the Primary bridge and runs the VPN core. The application also assembles `PrimaryUx` for this role. |
| Main User (Android user 0) with Companion management authority | [`CompanionRuntime`](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt) (`COMPANION`) | Connects to Primary. `CompanionRuntime` starts automatic Activation checks and the Main User VPN forwarding watcher. |
| Missing management authority, invalid profile selection or failed management observer registration | `UNSUPPORTED` | The main process starts no product runtime. The launcher shows Companion reinstall guidance in Main User and work profile reinstall guidance elsewhere. |

The app role determines the local VPN mode. Primary runs `CORE` and Companion runs `FORWARDER`. A process without VPN assembly uses `DISABLED`. [UX entry points](ui.md) · [VPN runtime](vpn-runtime.md)

Android package metadata uses version name `tekit` and code `110`. The product version is `3.0.0` in `BuildConfig.PRODUCT_VERSION` for both the App and Daemon. Settings displays the product version alongside the Android code. The APK also carries that product version in `assets/tekit-version.properties` for candidate inspection during self-update. [Gradle version catalog](../../gradle/libs.versions.toml) · [Self-update](installation.md#tekit-安装更新)

<a id="管理组件声明"></a>

### Management checks

The [manifest](../../app/src/main/AndroidManifest.xml) declares `PrimaryAdminReceiver` in `:primary_admin` with the `android.permission.BIND_DEVICE_ADMIN` permission and an [empty Device Admin policy list](../../app/src/main/res/xml/primary_admin.xml). Bootstrap registers tekit as Profile Owner in the Managed Profile. [Deployment grants](bootstrap-helper.md#部署授权)

- **Primary** requires the work profile pointer to select the current Managed Profile in Main User's profile group. tekit must be its Profile Owner, the designated admin must be active and local Always-on VPN policy must be readable.
- **Companion** requires Device Owner or Profile Owner in Main User, the active admin and the same local VPN policy access. Both roles also check that Lockdown is readable on Android 10 and later. An unset VPN policy is valid.
- **Companion connection** runs in the main App process on each side. Each side checks local management authority and that its UID belongs only to tekit. The bridge uses the current profile selection and an authorized URI. Companion can release a stored grant after the selection changes. [Companion bridge](bridge.md#profile-status-sharing)

Installing the APK in Main User establishes package presence. Companion startup also requires a Main User owner assignment. The [emulator fixture](../../tools/emulator/run.js) supplies a test Profile Owner in user 0. Bootstrap can create the Managed Profile independently of that assignment.

The Application rechecks its role on Android owner changes and, outside Main User, work profile pointer changes. If authority fails, the Application withdraws [Daemon attachments](bridge.md#app-side-binder-replacement) and asks the runtime to release its [peer connection](bridge.md#endpoint-exchange). Product entry points recheck their local authority while open. The Companion grant receiver checks authority when it takes and accepts the persisted URI read grant. If acceptance fails, it releases the newly acquired grant. [Cross-profile handoff](bridge.md#cross-profile-handoff)

<a id="产品运行时与业务操作"></a>

## Primary startup and product state

[`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) serializes loading, persistence and publication of the product record in device-protected storage. When the file is missing, Primary creates it with `companionSetupIntent=PENDING` and `installerConfigPending=true`. Once the published record has `installerConfigPending=false`, Primary starts the VPN policy watcher, log collection, update recovery, Daemon handshake and Companion connection observation. An existing record with that value is ready at load time.

[`PrimaryUx`](../../app/src/main/kotlin/app/tekit/ui/PrimaryUx.kt) starts the local Dock while Primary loads the record. It supplies the task session and Bluetooth preference to Dock. Primary signals when configuration is ready, including after a successful retry. At that point the UX starts the floating shortcut with a stream of Dock opening modes.

Settings passes the startup options through `PrimaryRuntime` to `PrimaryState`, which decodes the installer payload and saves any pending configuration before Settings reports readiness. On a load or save failure, Settings displays the error and reports the failed preparation to Bootstrap for the matching request. The Bootstrap startup receipt also requires the Settings window to be resumed and focused after unlock with management access. [Product record and installer configuration](state.md) · [Primary readiness](bootstrap-helper.md#primary-就绪)

`PrimaryRuntime` exposes [`PrimarySnapshot`](../../app/src/main/kotlin/app/tekit/primary/PrimarySnapshot.kt) through `snapshotFlow` and `snapshot`. It publishes the product record, the generation of the ready Daemon session, status and permission readings, and messages from operations. Display-only screens consume a snapshot. The Dock observes the Bluetooth preference and uses a [task session](../../app/src/main/kotlin/app/tekit/primary/PrimaryDockTasks.kt) bound to a ready Daemon attachment.

Writes publish after persistence succeeds. Write errors propagate to the caller. A failed user configuration save also updates `lastError`. Once initial configuration is settled, a change to the derived `DevicePolicy` schedules a policy submission, including changes to the Dock Assistant preference. Changes to `logCollect` independently schedule a log capture refresh. A local save completes after publication. The caller can use the saved values while reconciliation runs.

### Primary commands

| Owner | Responsibility |
| --- | --- |
| [`ProfileApps`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt) | Lists Managed Profile apps and builds uninstall Intents. |
| [`PrimaryProfileInstall`](../../app/src/main/kotlin/app/tekit/primary/apps/PrimaryProfileInstall.kt), exposed as `PrimaryRuntime.profileInstall` | Chooses the Managed Profile installation path at dispatch. It sends an online install through Daemon after Primary writes the install allowlist, or uses the local system installer when Daemon is not ready. [Installation](installation.md) |
| [`ProfileInstall`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileInstall.kt) | Owns the local Managed Profile PackageInstaller session, installation readback and expansion files. [Installation](installation.md) |
| [`InstallAllowlist`](../../app/src/main/kotlin/app/tekit/primary/apps/InstallAllowlist.kt) | Ensures the device install allowlist entry for Primary's Managed Profile installation and tekit update paths. |
| [`MainUserApps`](../../app/src/main/kotlin/app/tekit/primary/apps/MainUserApps.kt), exposed as `PrimaryRuntime.mainUserApps` | Installs and uninstalls Main User packages through Daemon. It reads the OEM catalogue and reconciles install claims against observed installed versions. It saves managed file installs and claims through `PrimaryState`. [Installation](installation.md) |
| [`PrimaryCatalogue`](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryCatalogue.kt), exposed as `PrimaryRuntime.catalogue` | Registers and deletes Outside Apps catalogue rows through Daemon and maintains their tracked scope through `PrimaryState`. [MDM catalogue](mdm.md) |
| [`PrimaryAppList`](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryAppList.kt) | Uses `ifly.login` to obtain OEM login details, prepares the OEM app list, submits reviewed changes and saves the blocklist. Primary publishes operation messages and errors in its snapshot. [App list planning and submission](mdm.md#应用列表计划与提交) |
| [`PrimaryDisplay`](../../app/src/main/kotlin/app/tekit/primary/PrimaryDisplay.kt) and [`DisplayTrials`](../../app/src/main/kotlin/app/tekit/primary/DisplayTrial.kt) | Serialize density commands and track the current trial. The trial uses the session that supplied the baseline. If the window closes before receiving the acknowledged trial, Primary requests cancellation through the original session. Cancellation from an older window applies only to its own trial. [Display state](state.md) |
| [`PrimaryVpn`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt), exposed as `PrimaryRuntime.vpn` | Handles switch changes, process lookup and kernel reloads. Settings observes service and reload status here. |
| [`PrimaryProfileConnection`](../../app/src/main/kotlin/app/tekit/sharing/PrimaryProfileConnection.kt), exposed as `PrimaryRuntime.profileConnection` | `PrimaryRuntime.companionSession` holds a process-local peer ID and the latest accessibility binding observation. A null session means the connection is down. Companion setup observes changes to the ID so binding updates leave installation retries intact. |
| [`SelfUpdate`](../../app/src/main/kotlin/app/tekit/primary/update/SelfUpdate.kt), exposed as `PrimaryRuntime.selfUpdate` | Updates Primary and confirms the installed APK against the saved target. `PrimaryState` persists the update record. Recovery runs after initial configuration and when Daemon attaches. [Update implementation](installation.md#tekit-安装更新) |
| [`PrimaryCompanionSetup`](../../app/src/main/kotlin/app/tekit/primary/PrimaryCompanionSetup.kt), exposed as `PrimaryRuntime.companionSetup` | Maintenance requests setup or removal directly from this controller. Managed Profile deletion goes through `PrimaryRuntime.deleteManagedProfile` on a ready session. Each operation returns its own result to the requesting UI. [Removal and deletion](removal.md) |
| [`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) | Sends OEM activity requests through the ready Primary session and reports `NEEDS_DAEMON` if the session or operation is unavailable. |
| [`PrimaryDaemonSession`](../../app/src/main/kotlin/app/tekit/primary/PrimaryDaemonSession.kt) | Sends `system.stop` to the ready attachment and marks that attachment as stopping after a successful reply. A failure reaches the requesting UI. Primary publishes the error in its snapshot only while the original attachment is ready. |

<a id="daemon-握手与-companion-设置"></a>

## Daemon attachment and Companion setup

[`BridgeProvider`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) accepts Daemon's Binder connection when its `productVersion` matches the App's product version. Daemon verifies the returned product version and Android version code before accepting the session. [`DaemonRegistry`](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) tracks the current attachment and its generation and listens for Binder death. [Bridge attachment and sessions](bridge.md)

[`PrimaryDaemonSession`](../../app/src/main/kotlin/app/tekit/primary/PrimaryDaemonSession.kt) marks an attachment ready after checking Daemon's identity and its view of the Primary session, pushing policy and reading permissions.

1. Call `system.hello` and `system.status`. Both replies must report the App's `BuildConfig.PRODUCT_VERSION`, the same positive PID and the same UID. Daemon must be serving or holding the exclusive gate. Status must report a connected Primary with the local App UID. The read phase retries up to three times at 200 ms intervals on `PERMISSION_DENIED` or `UNAVAILABLE` while Daemon publishes the AppSession.
2. Push the policy derived from the persisted record through `system.policy`, then read `system.permissions`. Handshake and regular policy writes share a lock and read the latest saved configuration after acquiring it.
3. Publish readiness only if the attachment still matches the active handshake. Primary then accepts business RPCs. A replacement cancels the handshake and any status refresh in progress.

Overview refresh reads `system.status` before `system.permissions`. A status reply that contradicts the accepted Daemon identity, lifecycle or Primary connection withdraws readiness immediately. The permission read is skipped and Dock loses access to session tasks. A transient RPC failure preserves the last permissions and reports the error.

Each ready session serializes refresh with `system.repair` and publishes the permission snapshot and any error together. A replacement session can proceed immediately and ignores late replies from its predecessor. If the attachment is still connecting or its handshake failed, refresh waits for or starts the handshake.

After a successful handshake, `PrimaryCompanionSetup` schedules `companion.setup` on the ready attachment if the record is `PENDING` and the process has yet to request setup. An empty failure list on the original ready attachment confirms installation and records `DONE` if the intent is still `PENDING`. A failed or uncertain reply leaves a pending intent available for a later process. Network and Maintenance can request setup when the session is ready and neither setup nor removal is active. Primary saves `PENDING`, sends one request on that session and returns the operation’s result to the page. `PrimaryCompanionSetup.operation` reports `SETUP` or `REMOVE` from reservation through job completion, and `null` while idle. The operation belongs to Primary’s application scope and survives closure of the requesting page.

When automatic setup succeeds and confirms installation for the first time, Primary offers a connection to a resumed Settings window. A confirmation already present at setup admission or received through a live session during setup suppresses the offer. The offer expires if no window is listening. After the result is saved, `PrimaryCompanionSetup` checks that installation is confirmed, setup is `DONE` and the controller is idle. Both automatic and explicit offers require the same setup to remain current, a foreground window and no intervening Companion connection. Primary rechecks these conditions after reading the URI grant. A change of Daemon after the write leaves the offer valid. If the grant is inactive, Settings launches the [Companion connection](bridge.md#cross-profile-handoff). The connection itself runs independently of Daemon.

If Daemon confirms the installed package and reports setup failures, Primary records installation, preserves the setup intent and reports the failures. The failed attempt never launches a connection. With a storage I/O error, Primary retries a confirmed result write up to twice at one-second intervals. Setup stays reserved during the waits. Each attempt checks the original ready Daemon attachment and uses the latest saved intent, preserving a concurrent `MANUAL_ONLY` selection. Daemon receives one setup request. A permanent write failure reports the save error alongside any setup failures.

When Daemon becomes ready or the user refreshes Settings, Primary can read the Main User installation through `companion.installed`. This read is independent of the setup intent and requires an idle controller with no connected peer. Primary discards a stale response and keeps the saved observation if Android cannot confirm package state. A confirmed external removal clears the installation record and resets Home to Off in the same write.

The installation record is independent of the setup intent and current connection. A live Companion session confirms installation even with Daemon offline. If an I/O error prevents the local write, Primary reports the first failure and retries every five seconds while the same session is active. It checks the session under the record lock before each write. The retry leaves the setup intent unchanged and sends no RPC. Disconnecting stops the retry and preserves the last saved record.

Removal saves `MANUAL_ONLY` before sending `companion.remove` on the selected ready attachment. If setup is active, the removal request stops after the save. While removal runs, Primary rejects duplicate removal and setup requests. Confirmed removal clears the installation record, switches the Home gesture mode to `OFF` if selected and prevents a lingering connection from immediately confirming installation again. [Product State](state.md#业务写入边界) · [Daemon-side Companion setup](daemon.md) · [Removal contract](removal.md#companionremove)

<a id="运行时权限维护"></a>

### Permission maintenance

Primary sends `system.repair` through the ready session and publishes the returned permission readings only to that session. Daemon runs a policy pass when Companion is installed in Main User and returns a read-only snapshot when Companion is absent. The repair pass and periodic policy application use the same accessibility ensurer to restore both the tekit accessibility service component and the enabled flag. [Daemon policy](daemon.md)

Daemon reports Android's accessibility configuration. Companion tracks the service binding in its own process and reports it to Primary on each [sync](bridge.md#grant-and-endpoint-exchange). Android can leave the component enabled while the service is unbound. Primary's Status page and Companion's [connection page](ui.md#manage-the-connection-and-read-saved-preferences) can show the missing binding even when the configuration check passes.

[The service](../../app/src/main/kotlin/app/tekit/EngineerModeActivationService.kt) reports a connection after receiver registration and service configuration succeed. If Android throws a runtime exception during setup, Companion logs the error and cleans up the partial connection. The failed connection cannot trigger activation.

On setup failure, unbind or destruction, the service clears its own connection before releasing the receiver and overlay. It cancels pending work and stops the current attempt. Cleanup leaves a replacement's connection intact.

Restore the Managed Profile's storage or install-source grants through [Bootstrap deployment grants](bootstrap-helper.md#部署授权). Authority checks at the product entry points determine when to open the read-only reinstall page. [UX entry points](ui.md)

<a id="解锁vpn-与激活"></a>

## Unlock, VPN and Activation

[`BootReceiver`](../../app/src/main/kotlin/app/tekit/BootReceiver.kt) receives `BOOT_COMPLETED` and brings up the app process. The role runtime arms the actions that wait for unlock.

[`UnlockState`](../../app/src/main/kotlin/app/tekit/UnlockState.kt) checks credential storage through `UserManager`. Screen actions also require `KeyguardManager` to report that the lock screen is dismissed. If Android throws during either check, the caller treats the corresponding state as locked.

### VPN policy and startup

[`PrimaryVpn`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt) publishes the VPN configuration when Primary first has a configured record and refreshes it when configuration, managed apps, the saved switch or pending Main User installs change. Changing the switch waits for the record to load, saves `vpnWanted` and wakes Primary's startup watcher. The cross-profile bridge reads the value from the published product state. Saving intent and reconciling local policy share a lock.

- [`PrimaryVpnStartup`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpnStartup.kt) starts watching once the profile is unlocked and Primary has a configured record. When the switch is on, it reconciles VPN policy in the Managed Profile and starts Core when policy is ready, the mihomo configuration is valid and the service is idle. It checks every five seconds, with an immediate wakeup when the switch changes.
- [`CompanionVpnStartup`](../../app/src/main/kotlin/app/tekit/companion/CompanionVpnStartup.kt) watches after unlock. It reconciles Main User VPN policy when the live Primary preference snapshot reports the switch on. Before starting the forwarder it checks the current endpoint for Core readiness and the TUN retry deadline. An unavailable endpoint resets the service start backoff so the next five-second check can start forwarding once the endpoint and local policy are ready. An off value stops forwarding and clears tekit's local policy. Loss of the snapshot stops forwarding and preserves the local policy.

Both watchers treat `Running` and `Starting` as live and back off failed starts from five seconds to one minute. VPN policy and service reconciliation run independently of the Daemon session. [`ProfileVpnPolicy`](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) uses the local management identity to manage Android's Always-on VPN and Lockdown. It distinguishes policy owned by another VPN package from missing authority, configuration or Android VPN permission. Disabling tekit's VPN clears only its own Always-on policy. [VPN runtime](vpn-runtime.md) · [VPN exchange](bridge.md#preference-sync-and-vpn-forwarding)

### Automatic Activation

Companion's [`ActivationController`](../../app/src/main/kotlin/app/tekit/companion/activation/ActivationController.kt) checks automatic Activation on unlock, accessibility service connection, Daemon disconnect and launcher entry. It requires an enabled `autoActivation` in `livePrimaryPreferences`, a connected accessibility service, an unlocked screen, a selected profile, no boot suppression and no recorded attempt for the current period. On a worker thread it confirms three continuous seconds of Daemon absence and reads the current preference through the live bridge. An uncertain Daemon probe, an unavailable snapshot or an off preference skips the attempt. If the trigger arrives before the first live snapshot, Companion waits for the next trigger. The live preference must be enabled at dispatch. Companion cancels a queued request if the accessibility service instance changes, the selected profile changes, local management access or the original live connection is lost or replaced, Daemon starts attaching or connects, or an unlock, attempt or suppression check fails. [Automatic Activation preference read](bridge.md#automatic-activation-preference-read)

Companion stores the [automatic attempt marker](../../app/src/main/kotlin/app/tekit/companion/activation/ActivationAttempts.kt) in device-protected SharedPreferences under `activation/attemptedPeriod`, keyed by boot count and APK update time. If Companion cannot determine the period, read the marker or save it before starting, it skips automatic Activation. Primary's manual Activation entry is independent of the automatic preference and attempt marker. Connection events and logs report the outcome. [Activation](../idea/activation.md)

<a id="日志采集与读取"></a>

## Primary log capture and reads

[`PrimaryLogs`](../../app/src/main/kotlin/app/tekit/primary/PrimaryLogs.kt) opens `/sdcard/tekit/logbuffer` after unlock, waiting up to 30 seconds for shared storage to mount. `AppConfig.logCollect.bufferMegabytes` sets capacity and defaults to 64 MiB. `LogCaptureState` exposes `revision`, `collecting` and `lastError`. Collector notifications refresh the visible content at most once every 250 ms.

While enabled and attached to a ready Daemon session, `LogCollector` maintains one logcat stream. It reads the backlog up to the stream's marker or time boundary and can take dmesg and logcat snapshots for events. Attachment changes close the old stream. If the stream fails while the session stays ready, it restarts with a backoff of one to 32 seconds.

`LogSession` writes to `LogBuffer`. `LogViewBuilder` creates the filtered view with event anchors. `PrimaryLogs` saves the filter through `PrimaryState` and uses it for both the log page and event exports. The private `LogContentProvider` (`app.tekit.logs`) supplies a single event as `text/plain` to an `ACTION_VIEW` recipient with read permission. Changes to the buffer path or format must agree with Bootstrap and the release package. [Log code](../../app/src/main/kotlin/app/tekit/logs)
