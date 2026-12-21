# VPN runtime

Primary owns the saved VPN switch and runs mihomo and the [Rewriter](rewriter-runtime.md) in the Managed Profile. Companion establishes a separate TUN in Main User and offers a descriptor copy over the Companion connection. One mihomo instance in Primary processes traffic from both TUNs. Per-user VPN policy, the Binder handoff and packet handling operate independently of Daemon. [VPN forwarding contract](bridge.md#preference-sync-and-vpn-forwarding)

<a id="每用户策略与关闭流程"></a>

## Switch and per-user policy

Primary loads `AppState.vpnWanted` from the product record. The switch in Network → Advanced saves the value before waking `PrimaryVpnStartup`. The page reminds the user to stay on Boot Network while VPN is off. The App's OEM request client manages Boot Network relay availability independently of the VPN switch. Primary can start its core with only the Managed Profile TUN. **Connect Companion** (连接 Companion) on the Network page opens one connection for reading the saved preferences and exchanging TUN status and descriptors. [Network UI](ui.md#network-ui) · [Boot Network relay](rewriter-runtime.md#主机侧-boot-网络) · [Cross-profile handoff](bridge.md#cross-profile-handoff)

`ProfileVpnPolicy` uses the local management identity and `DevicePolicyManager` to select tekit as the Always-on VPN provider and enable Lockdown within that Android user. Android grants VPN service authorization. Readiness requires tekit as the selected provider, Lockdown enabled, local owner authority and `VpnService.prepare(context)` returning `null`. The readiness result distinguishes another provider, missing authority, missing configuration or authorization, and failed policy reads. tekit changes only its own Always-on selection or an empty selection. [Management checks](app.md#management-checks) · [Android policy primitive](../primitives/05-state.md#57-devicepolicymanager-vpn-策略)

- **Primary.** Once the profile is unlocked and Primary has finished [initial configuration](state.md#installer-configuration), `PrimaryVpnStartup` follows the saved switch. When the switch is on, the watcher enables local policy when needed and requests Core startup after policy readback and mihomo profile validation. The watcher checks Primary's management authority on each pass. The Application also wakes it when a management change invalidates Primary's authority. If the profile pointer stops selecting Primary or authority cannot be verified, Core stops. The saved switch, Always-on VPN and Lockdown stay in place. The watcher can restart Core when authority returns.
- **Companion.** After unlock, `CompanionVpnStartup` follows `vpnWanted` in `livePrimaryPreferences`. The Main User page reads both connection status and the switch from this snapshot. Before changing Android policy or starting the forwarder, Companion verifies the persisted URI permission and selected profile, then rechecks the live connection and switch value. A failed permission or profile check ends that connection. The forwarder uses this same connection to check Core readiness before retaining a TUN.
- **Switch off.** Primary uses its saved off value and Companion uses the off value in the live preference snapshot. Each attempts to clear tekit's policy in its own user and stops its live service even if policy clearing fails.
- **Connection loss.** Companion clears the live preference snapshot, stops forwarding and keeps its Android policy. Lockdown can block Main User network access while forwarding is unavailable. The session becomes unavailable if either side loses management authority, the work profile pauses, the pointer changes or the grant is revoked. When the selected profile returns, Companion can reconnect with a valid grant and resume forwarding once its start checks pass. [Connection recovery](bridge.md#preference-sync-and-vpn-forwarding)

The startup watchers normally check every five seconds, with earlier wakeups for Primary switch changes or Companion preference updates. They use a start backoff from five seconds to one minute. The saved intent, local Android policy, local service state and mounted Companion token are independent readings. [Network UI](ui.md#network-ui)

Each user's VPN page offers Android recovery actions while that user's VPN intent is on. Missing service authorization offers the system consent prompt and VPN Settings. Missing configuration, another selected provider or an unavailable policy read offers VPN Settings. A successful consent result triggers a fresh policy read and retries startup only while the policy is ready and the user still has management authority and an on intent. `PrimaryVpn` checks Core authority and the settled product record. `CompanionVpnStartup` checks the live Primary connection, its read permission and synchronized intent before recovery and retry. [VpnRecovery.kt](../../app/src/main/kotlin/app/tekit/ui/VpnRecovery.kt)

<a id="服务入口和状态"></a>

## Service entry and state

After [role selection](app.md#runtime-selection-and-authority), Primary installs its core endpoint and Companion installs its forwarding endpoint in their respective processes. The [VPN process mode](../../vpn/src/main/kotlin/app/tekit/vpn/VpnProcessMode.kt) follows the installed [interface](../../vpn/src/main/kotlin/app/tekit/vpn/VpnBackhaul.kt). A process without a runtime stays `DISABLED`.

The app supplies a callback with each endpoint. `TekitVpnService` calls it on the VPN worker for app requests, Android Always-on starts and sticky restarts, including requests received while the service is running. Both callbacks read the current local VPN policy. Core also requires Primary management authority and a loaded product record with initial configuration complete and the VPN switch on. Core checks these conditions on kernel reload as well. Forwarder checks the live switch and Core readiness through `ForwarderBackhaul.isReady()`. If a check fails, the service stops and releases its resources. The startup watchers handle policy changes and retries.

| App endpoint | Service interface | Responsibility |
| --- | --- | --- |
| [Primary](../../app/src/main/kotlin/app/tekit/sharing/PrimaryProfileConnection.kt) | `CoreBackhaul` · `CORE` | Reports core readiness, takes a copy of the Main User TUN and asks Companion to resolve owners for traffic from that TUN. |
| [Companion](../../app/src/main/kotlin/app/tekit/sharing/CompanionProfileConnection.kt) | `ForwarderBackhaul` · `FORWARDER` | Publishes and withdraws the Main User TUN, checks whether Primary mounted it and handles attachment timeouts. |

Both endpoints use the same Binder session as preference sync and Dock. Each checks its peer's identity and authority. [Runtime selection and authority](app.md#runtime-selection-and-authority)

`VpnController` reads VPN authorization and sends `ACTION_START`, `ACTION_STOP` and `ACTION_RELOAD` to `TekitVpnService`. The service declines starts in `DISABLED` mode or before user unlock. A null Intent, `ACTION_START` or the system VPN action enters the foreground and schedules startup with `START_STICKY`. Stop, reload and unrecognized actions return `START_NOT_STICKY`. Lifecycle and kernel operations run on the single-threaded `tekit-vpn` dispatcher. The foreground notification uses channel `vpn` and ID `9097`, with service type `specialUse` on Android 14 and later.

| `VpnState` | Meaning |
| --- | --- |
| `Stopped` | The service is idle or finished normally. |
| `Starting` | The service is initializing. |
| `Running(controller, secret, rewriterPort)` | Core publishes `127.0.0.1:9097`, a controller secret and the local Rewriter port. Forwarder publishes `("forwarder", "", 0)` when its local TUN is established. Attachment is tracked by the session token. |
| `Failed(message)` | A startup or running kernel operation failed and the service entered cleanup. |

<a id="primary-的-tun-和内核"></a>

## TUN and core configuration

Both modes use the same Android TUN builder with session name `tekit`, MTU 9000, addresses `172.19.0.1/30` and `fdfe:dcba:9876::1/126`, default routes for IPv4 and IPv6, and DNS `172.19.0.2`. The interface is nonblocking and is marked unmetered on Android 10 and later. The builder excludes `app.tekit` from the VPN to keep its own sockets out of the tunnel. An empty result from `establish()` fails startup as revoked VPN authorization.

Core requires a published `VpnConfig` and the APK's `BuildConfig.DEFAULT_REWRITER_PEM`. It prepares `files/mihomo` in device-protected storage, installs the metacubexd dashboard in `ui`, starts the local Rewriter, and reads `profile.yaml`. A missing profile uses the built-in `MATCH,DIRECT` configuration. Core generates its controller secret from 16 random bytes encoded in hex. [Rewriter runtime](rewriter-runtime.md) · [Release inputs](release.md)

`MihomoCore.start` takes the profile and `CoreOverrides`. The native merge replaces the profile's inbound listeners, controller and dashboard settings with the supplied TUN descriptors, controller, secret and UI directory. The TUN listeners use the Android TUN prefixes and gVisor stack, with routes set by Android. The merge adds a loopback `tekit-rewriter` proxy and places its domain rules ahead of user rules. It supplies `MATCH,DIRECT` for an empty rule list and enables fake-IP DNS when the profile omits DNS configuration. Disabling `findProcess` forces `find-process-mode: off`. Core first starts the Managed Profile TUN and reports readiness to the session. [Native profile merge](../../mihomo/src/main/go/profile.go)

<a id="companion-转发和第二路入站"></a>

## Companion TUN attachment

Before and after establishing the Main User TUN, the forwarder checks local authority, a live connection with Primary’s VPN switch on, Core readiness and the attachment retry deadline. Companion's service holds the original descriptor and assigns each TUN a UUID. Its session retains a copy and publishes a token formed from the session nonce and TUN UUID. Primary calls `ICompanionEndpoint.take()` to receive a separate copy. A withdrawn or invalid publication closes the session's copy. [Descriptor exchange](bridge.md#descriptor-ownership-and-disconnection)

Core observes the peer ID from Primary's shared connection. On disconnect or replacement it drops the previous Companion inbound. A new peer triggers an immediate TUN read, followed by a two-second delay between samples. Polling stops while disconnected. Updates to the same peer's accessibility status leave the TUN in place.

The VPN worker waits up to two seconds for a read. A synchronous Binder call can outlive that deadline, so the process allows one outstanding read per peer and two in total. A replacement peer can supply its TUN while an earlier peer's read is stalled. A late or superseded reply closes its descriptor without mounting it.

| Channel sample | Mounted token | Core action |
| --- | --- | --- |
| `Unavailable` or `Absent` | None | Keep the Managed Profile TUN. |
| `Unavailable` or `Absent` | Present | Remove the Companion inbound. |
| `Offered(token)` | None | Attach the Companion inbound. |
| `Offered(token)` | Same | Close the duplicate descriptor. |
| `Offered(token)` | Different | Replace the Companion inbound. |

For attach, replace and removal, the service reapplies the running profile with the target `forwardTunFd` and keeps the Primary TUN and other overrides. The native listeners own their descriptors after acquisition. Kotlin calls `detachFd()` before passing a descriptor to native code and closes it if the call fails before reaching native start. Native start closes new descriptors that it receives and leaves unused. Primary publishes the mounted token after native startup succeeds. Failure to apply a Companion inbound triggers Core cleanup.

Each Main User TUN publication has a ten-second window for Primary to acknowledge its token. Companion checks the acknowledgment on each offer. A matching acknowledgment renews the window. On expiry the endpoint withdraws that publication, waits 15 seconds before accepting another offer and tells the service to stop. A replacement connection starts with its own window and no retry delay. During shutdown the service withdraws only the TUN with its original UUID.

<a id="策略连接归属与重载"></a>

## Rewriter policy, connection owners and reload

While the saved switch is on, `PrimaryVpn` publishes a `VpnConfig` from `AppConfig`, managed apps and in-flight installs. It publishes `null` when the switch is off. `VpnConfig.toPolicy()` combines the package inputs, trims whitespace and removes empty and duplicate names. Rewriter reads this policy and `LocalAdminController` on each request. Both TUNs use the same Rewriter routes. [Rewriter runtime](rewriter-runtime.md)

With `findProcess` enabled, `ConnectionOwners` supplies mihomo's connection owner resolver. `companion-tun` uses `CompanionOwnerBridge` to ask Companion for the owner in Main User. Other inbounds resolve in the Managed Profile. The Companion endpoint requires the current session and a published lease. Missing sessions, failed calls and unknown owners yield no result. Each user resolves UIDs through `ConnectivityManager.getConnectionOwnerUid` on Android 10 or later and `ProcNetSockets` on Android 9. On Android 9 an exact local address takes precedence over a wildcard bind. If the best matching rows disagree on the UID, the owner is unknown. Each side maps the full Android UID to a package name or shared user ID in its own user. A socket from another user stays unidentified even if both users have the same package installed. Package changes invalidate the name cache. Companion creates its cache and package observer on the first lookup for a published TUN. Withdrawing or replacing the TUN releases both resources and invalidates any lookup in progress.

`VpnController.reload` accepts one reload at a time for a running Core. It rereads and validates the profile and applies the latest `findProcess` setting with the current descriptors, controller and Rewriter overrides. A profile edit takes effect on reload or Core startup. `KernelReloadState` reports validation errors and keeps the running kernel in place. An apply failure ends the service with `VpnState.Failed`. The Rewriter domain rule list is generated at Core startup and reused for reloads and Companion TUN changes.

## Service cleanup

Android VPN revocation, stop requests and service destruction all release runtime resources. Core clears readiness, cancels the Companion watcher, stops mihomo, closes the Rewriter and owner resolver, and ends the local administrator window. Forwarder cancels and joins its offer loop before withdrawing the published lease and releasing its original descriptor. Both modes remove the foreground notification and publish an end state. Service destruction preserves a recorded `Failed` state.

<a id="升级注意事项"></a>

## Upgrade checks

- Keep descriptor ownership explicit at the service, session, native entry and listener boundaries. Every new Main User TUN needs a new token. [VPN forwarding contract](bridge.md#preference-sync-and-vpn-forwarding)
- Verify policy set and clear, grant acceptance and revocation, recovery after reboot and work profile pause, traffic and owner lookup on both TUNs, and Lockdown while the session is unavailable on the target Android system.

<a id="代码路径"></a>

## Code paths

| Responsibility | Source |
| --- | --- |
| Switch and per-user policy | [PrimaryVpn.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt) · [PrimaryVpnStartup.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpnStartup.kt) · [CompanionVpnStartup.kt](../../app/src/main/kotlin/app/tekit/companion/CompanionVpnStartup.kt) · [ProfileVpnPolicy.kt](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) |
| Service and app control | [TekitVpnService.kt](../../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt) · [VpnController.kt](../../vpn/src/main/kotlin/app/tekit/vpn/VpnController.kt) |
| Lease, attachment and owner routing | [CompanionProfileConnection.kt](../../app/src/main/kotlin/app/tekit/sharing/CompanionProfileConnection.kt) · [PrimaryProfileConnection.kt](../../app/src/main/kotlin/app/tekit/sharing/PrimaryProfileConnection.kt) · [CompanionTunPolicy.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionTunPolicy.kt) · [ConnectionOwners.kt](../../vpn/src/main/kotlin/app/tekit/vpn/ConnectionOwners.kt) |
| Profile, settings and native kernel | [ProfileStore.kt](../../vpn/src/main/kotlin/app/tekit/vpn/ProfileStore.kt) · [VpnConfigMapping.kt](../../app/src/main/kotlin/app/tekit/primary/VpnConfigMapping.kt) · [MihomoCore.kt](../../mihomo/src/main/kotlin/app/tekit/mihomo/MihomoCore.kt) · [kernel.go](../../mihomo/src/main/go/kernel.go) |
