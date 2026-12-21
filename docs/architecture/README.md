# tekit architecture

Android tracks `app.tekit` installation separately in Main User and the Managed Profile. Each
signed APK contains both roles. Primary owns Product State, the main UX and the VPN core
in the selected Managed Profile. Companion uses the connection to Primary for Main User Dock
navigation, automatic Activation and VPN forwarding. Daemon performs device operations for
one fixed Managed Profile and Main User.

[Product ideas](../idea/first-install.md) · [Platform primitives](../primitives/README.md) · [Implementation](../implementation/README.md) · [Glossary](../glossary.md)

<a id="installation-and-roles"></a>

## Installation and runtime roles

| Entry point | Location | Responsibility |
| --- | --- | --- |
| Host installer | Node.js in `boot/` | Starts Bootstrap over an authorized ADB connection, matches the installed APK digest to the host file and reports Daemon assistance separately. [Host installer](../../boot/README.md) |
| `BootstrapMain` | `:bootstrap`, Android ADB shell | Selects or creates the Managed Profile, deploys Primary and confirms readiness through the Primary Settings receipt. [Bootstrap implementation](../implementation/bootstrap-helper.md) |
| `DaemonMain` | `:daemon`, Android system UID 1000 | Serves the fixed Managed Profile and applies device policy and package operations in Main User. Establishes a separate session for each app instance. [Daemon implementation](../implementation/daemon.md) |
| `PrimaryRuntime` | `app.tekit.primary` in `:app`, Managed Profile | Owns Product State, commands, the VPN core, logs and the Companion connection. Manages the profile's apps locally and requests device operations through its Daemon session. |
| `CompanionRuntime` | `app.tekit.companion` in `:app`, Main User | Maintains the direct connection to Primary and observes Daemon. Uses live Primary preferences to gate Dock navigation, automatic Activation and Main User VPN. |
| [UX entry points](../implementation/ui.md#界面入口与角色) | Activities and `app.tekit.ui` in `:app` | `MainActivity` dispatches by local role. `PrimaryUx` starts Dock in the Managed Profile. Settings renders Primary's snapshots and launches the Companion handoff. Companion presents Main User VPN and read-only preferences and forwards Assistant requests to Primary. |
| Host Rewriter | Node.js in `boot/` | Serves OEM routes and the Boot Network's private API independently of the host installer and the device VPN. [Host suite](../../boot/README.md#rewriter) |

The `:app` APK includes `:bootstrap` and `:daemon` through `runtimeOnly` dependencies. Android runs
their entry points in separate processes. The App compiles against shared `:protocol` message
types and `:bridge` Binder interfaces. `:activation` supplies automation used by Bootstrap and
the App. `:hidden-api` supplies compile-time Android framework stubs for Bootstrap and Daemon.
`:app` owns the cross-profile connection and gives `:vpn` access to TUN descriptors and owner lookups.
`:vpn` supplies the VPN service, `:mihomo` supplies the native core, and
`:rewriter` uses the `:okhttp` fork for device-side network rewriting.
[Build module dependencies](../implementation/build.md) · [UX implementation](../implementation/ui.md)

### Runtime assembly and access

`TekitApplication` checks management authority before assembling a runtime in the app's main
process. Both roles require an Android UID exclusive to tekit, an active admin and readable local VPN policy.
Each runtime owns its side of the shared connection and the URI grant record for its Android user.
Primary serves the bridge and tracks the live Companion session. Companion holds the synchronized
preferences. Each runtime also installs its endpoint for the local VPN service. The connection
stays active with the VPN switch off.

- **Primary** requires the Managed Profile selected by the work profile pointer, membership in
  Main User's profile group and tekit as Profile Owner.
- **Companion** requires Main User (Android user 0) and tekit as Device Owner or Profile Owner
  there. Its product functions also require live preferences from Primary.

A main process that fails these local checks has no runtime and reports `UNSUPPORTED`. The launcher
shows read-only reinstall guidance for that Android user. A peer going offline leaves the local
role intact. Primary keeps its local functions and Companion discards its live preferences.

Each main App process observes Android owner changes. In the Managed Profile it also observes
the work profile pointer. Each change prompts a fresh authority check, even with all windows
closed. If the local role loses authority, the App drops its Daemon attachments and live peer
connection. Primary rechecks the VPN core. Companion clears its synchronized preferences.
Saved product settings, installation records and established Android URI grants survive this
local cleanup.

Product windows recheck authority on entry, foreground return, new requests, window focus and
management changes. A mismatch closes the affected window and opens the read-only status page.
Primary enables device operations after the identity checks, policy submission and
permission reads succeed on the same Binder attachment. If a status refresh reports a different
Daemon process or loses the Primary attachment, Primary withdraws access to Daemon operations
and Dock tasks even while the Binder is alive.
[App implementation](../implementation/app.md#进程与角色)

### Companion connection

Primary's foreground Settings window starts the connection after first setup or when the user
chooses **Connect Companion**. Android's parent-profile forwarder delivers one implicit activity
intent to Companion. Companion verifies the package and selected profile,
persists URI read access and establishes the connection without another tekit prompt. Both
sides check their management authority and the work profile pointer.

On each sync, Companion reports whether its accessibility service is connected and supplies
the reverse endpoint for Main User TUN delivery and owner lookups. Primary returns its saved
preferences and core TUN status. It discards the service observation when the session ends.
Fresh reads through `readPreferences(nonce)` require that same live Companion session.
Companion uses one nullable
`livePrimaryPreferences` snapshot for display, Dock navigation, automatic Activation and VPN.
Companion holds this snapshot in memory for the lifetime of the connection. On connection loss,
it discards the snapshot and stops forwarding. It can reconnect while Android retains URI access. Companion writes Android VPN policy
only with a live snapshot. Either side can disconnect. The bridge operates with Daemon offline.
[Cross-profile handoff](../implementation/bridge.md#cross-profile-handoff)

```mermaid
flowchart LR
  subgraph Managed["Managed Profile"]
    Primary["Primary · Product UX, state and VPN core"]
  end
  subgraph Main["Main User"]
    Companion["Companion · Activation, forwarding and system entry points"]
    Outputs["Main User settings and system services"]
  end
  Primary <-->|"Companion connection · Preferences, Dock and VPN"| Companion
  Primary ---|"Primary session"| Daemon["Daemon · Fixed profile target"]
  Companion ---|"Companion session"| Daemon
  Daemon -->|"Fixed Main User scope"| Outputs
```

> Companion's live preferences come from one direct connection to Primary and gate its product functions.

<a id="daemon-dependencies"></a>

## Daemon dependencies

| Capability | Requires a ready Daemon connection | Owner and prerequisites |
| --- | --- | --- |
| Primary Settings, status, and Dock through Files or the floating shortcut | No | Primary checks its Android management authority. Overlay also requires Android's overlay permission. The local app grid works while Daemon is offline. |
| Select Dock's Home mode | Yes | Primary requires confirmed Companion installation and a ready session to request the Main User Assistant assignment. Off and Overlay can be selected locally. |
| Save VPN process lookup, Rewriter preferences or log collection settings | No | Primary saves the record locally. A log settings change refreshes capture configuration. Log streams that read from Daemon require a ready session. |
| Load Dock's recent tasks, usage history and snapshots, or act on tasks | Yes | Primary binds task operations to its ready session. The local app grid stays usable when that session ends. |
| List, launch and uninstall apps in the Managed Profile | No | Primary uses the profile's package service and Android's uninstall UI. It checks for package absence after a successful uninstall receipt. |
| Install an app in the Managed Profile | No | Primary writes the install allowlist and owns the result. With a ready Daemon session, Daemon runs the profile's system-installer session; when Daemon is offline, Primary submits a local `PackageInstaller` session and handles Android's confirmation. Primary checks the receipt and verifies the installed package name, full version and selected splits in the profile. |
| Read a Main User package's installed version | Yes | Daemon queries the Main User package service. Primary can check a package even when it has no catalogue row. |
| Install or uninstall an app in Main User | Yes | Daemon uses Main User package services. Installation requires an OEM catalogue row matching package name and version. Uninstall leaves the row in place. |
| Read, register or delete OEM MDM catalogue rows, apply reviewed changes and refresh the catalogue | Yes | Daemon uses the Main User OEM Provider and refresh interface. Registration writes catalogue metadata. Primary owns the scope and approves changes. |
| Configure, recover and run the Managed Profile VPN | No | Primary owns the switch and core configuration. The profile must be unlocked and have local management authority, tekit Always-on VPN, Lockdown and Android VPN permission. Android's consent and VPN settings open in the local user. |
| Configure and run the Main User VPN, forward traffic and resolve connection owners | No | Companion needs local management authority and live Primary preferences to configure VPN policy. Forwarding requires the switch on, the Primary core ready, and Main User's tekit Always-on VPN, Lockdown and Android VPN permission. |
| Open the local administrator login window | Yes | The VPN must be running. Daemon opens the system login UI. |
| Install and set up Companion | Yes | Primary requests setup. Daemon installs and configures Companion in Main User, then verifies Device State and a matching Companion session. The session requires local management authority. |
| Check whether Companion is installed while disconnected | Yes | Primary reads the installed bit through Daemon's Main User package service. A live Companion connection independently confirms installation. |
| Connect Companion | No | Primary starts one handoff to Companion in Main User. Both sides must pass their management and profile checks. Android manages the URI read access used to open the bridge. |
| Apply Main User device policy or run display density trials | Yes | Primary supplies the intent. Daemon applies and reads back Device State in Main User. Ongoing policy application follows actual Companion installation state. |
| Check the Main User accessibility service binding | No | Companion reports its local binding to Primary over the live connection. Primary shows an unknown binding when the connection is unavailable. |
| Read or repair Main User accessibility configuration from Primary | Yes | Daemon checks Android's enabled service list and accessibility switch. Android controls when the service binds. |
| Open Primary Dock from the Main User launcher or Assistant | No | Companion checks local authority and requests Dock on its live Primary connection. Primary requires Home mode and confirmed Companion installation before opening Dock. |
| Update tekit | Yes | Primary writes the install allowlist and sends the selected signed APK. Daemon installs it in Primary's Managed Profile and confirms the exact installed APK before requesting a restart. |
| Remove Companion | Yes | Daemon handles Main User cleanup and verifies Companion's absence. The requesting UI receives the removal result directly. |
| Delete the Managed Profile | Yes | Daemon asks Android to delete its fixed profile target and verifies absence. The requesting UI receives the deletion result if the Primary process survives long enough. |
| Deploy Primary or activate Daemon manually or automatically | No | Bootstrap verifies deployment through the Primary Settings receipt and reports Daemon assistance separately. Activation starts Daemon and confirms success through its connection back to the App. |
| Turn automatic Activation off | No | Primary saves the preference. Companion reads the off value through its live connection. |
| Turn automatic Activation on | No | Primary saves the preference. Companion reads the on value through its live connection. An automatic attempt still requires the local Activation conditions. |
| Check whether automatic Activation is permitted | No | Companion requires a live snapshot with the selected Primary's saved preference set to on. |
| View Primary's saved automatic Activation and VPN preferences from Companion | No | Companion reads through the same bridge. The source must match the work profile pointer and be available and unlocked. |

<a id="ownership"></a>

### State ownership

Primary assembles product services and publishes a snapshot for the UX. Each service owns its
commands, and all Product State writes go through `PrimaryState`. `MainUserApps` handles Main User
package changes and can settle install claims by reading Android's installed version through Daemon.
`PrimaryCatalogue` manages Outside Apps registration and its tracked scope. The services serialize
package changes, catalogue mutations and claim reconciliation with reviewed catalogue updates.
Primary interprets each operation's result for Apps and Maintenance. If a request may have
taken effect, the UI reports the uncertainty and offers the recovery action for that operation.
[Primary commands](../implementation/app.md#primary-commands)

| State | Authority and write boundary |
| --- | --- |
| Product State | Primary is the only writer. It saves configuration, Companion setup intent and confirmed installation, Dock mode, VPN intent, managed apps and outstanding install claims, catalogue scope, the app list blocklist, display trials, update records and log filters. |
| Companion connection | Primary owns the outgoing connection and supplies saved preferences and core TUN status. Companion uses Android's persisted URI permission to open the Binder. Its in-memory preference snapshot exists only while connected. Either app can disconnect. |
| Main User device policy outputs | Primary derives policy from saved intent and its Companion installation record. Daemon applies Main User device settings, including Dock's Assistant assignment. Companion manages Main User VPN policy from Primary's live switch. |
| Android users, owner authority and package installation | Android user, device policy and package services own these facts. Bootstrap reads and writes the tekit work profile pointer. Daemon handles profile deletion and clears the matching pointer. |
| Install allowlist | Primary writes the entry before a Managed Profile app install through the Daemon path and before a tekit update. Daemon writes entries for its Main User installation operations, where Companion has no profile-owner or MDM write authority. |
| MDM catalogue | The OEM `mdmservice` Provider owns the rows. Primary chooses the scope and approves changes. Daemon performs reads and writes. |
| Display | Daemon owns the Main User density baseline, trial timer and rollback. Primary saves the product's trial record. |
| VPN | Primary owns the switch, core and rule configuration. Android owns VPN policy and permission in each user. Companion creates the Main User TUN and passes a file descriptor copy to Primary over the Companion connection. |
| Activation bookkeeping | Companion records automatic attempts in device-protected storage for the current boot and app installation period. On explicit stop, Daemon attempts to write suppression for the current boot. Companion reads that marker. |
| Companion setup recovery journal | Daemon owns the journal in Main User system settings and uses it to recover interrupted setup writes on the next setup request. |
| Primary's Daemon readiness | The app's Binder registry tracks attachments and deaths. Primary's session owns handshake progress and readiness for the current attachment. |
| Daemon Runtime State | Daemon owns its fixed target, role sessions, received policy, policy reconciliation loop and log streams. A replacement process opens its own sessions and receives policy again. |

The fixed Main User scope includes system settings, package and installer services, display,
policy reconciliation, the OEM catalogue, the install allowlist and helper policy rows.
[State implementation](../implementation/state.md) · [Daemon implementation](../implementation/daemon.md) · [Bridge implementation](../implementation/bridge.md)

<a id="primitive-composition"></a>
<a id="平台能力组合"></a>

### Platform capabilities

| Product capability | Composition | Primitive |
| --- | --- | --- |
| Package installation | Primary installs Managed Profile apps locally when Daemon is offline and uses Daemon's system-installer path when it is ready. For Main User, Daemon coordinates the catalogue, install allowlist and PackageInstaller. | [Installation](../primitives/03-install.md) |
| App catalogue | Daemon reads and writes the OEM Provider and requests refreshes. Catalogue sync applies the entries Primary approves. | [MDM Provider](../primitives/02-mdmservice.md) · [OEM API](../primitives/04-api-server.md) |
| Device policy | Primary supplies intent. Daemon reconciles policy against actual Main User installation state. | [System state](../primitives/05-state.md) |
| VPN rewriting | Primary publishes configuration. The device core applies rules and local policy to requests. | [Rules](../primitives/08-rules.md) · [Rewriter](../primitives/11-rewriter.md) |
| Profile selection and Daemon sessions | Bootstrap selects the work profile. Daemon verifies the target and establishes a session for each role. | [Platform APIs](../primitives/07-hidden-api.md) · [Cross-user bridge](../primitives/10-bridge.md) · [ACL](../primitives/12-acl.md) |
| Cross-profile bridge | Android forwards an implicit activity intent with URI read access. The Provider returns one Primary Binder for saved preference reads and the VPN exchange. | [Cross-profile Intent and URI read grant](../primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |

<a id="business-paths"></a>
<a id="first-install"></a>
<a id="bootstrap"></a>
<a id="首次安装与资料建立"></a>

## Bootstrap and profile deployment

With Main User unlocked and ADB authorized, Bootstrap reads the work profile pointer in
`Settings.Global.tekit_managed_profile_user`. If absent, Bootstrap asks Android to create a
Managed Profile and immediately saves the returned user ID before installing Primary or registering
it as Profile Owner. Android owns profile creation and management authority. A retry uses the
saved pointer. If the selected profile has a verified Primary installation and tekit owns it,
Bootstrap can finish an interrupted first start. An initialized profile must already be running
and unlocked for reinstallation. An unowned profile requires separate recovery.

Bootstrap opens Primary's `SettingsActivity` in the target profile and waits for that launch's
result. Primary prepares the product record, including eligible installer configuration.
A load or save failure stops deployment as soon as Bootstrap receives the matching failure.
Primary acknowledges readiness when Settings is resumed and focused in the unlocked profile
with management access. Bootstrap confirms the pointer and installed package before reporting the
base APK's SHA-256 to the host. The host verifies the digest independently of Daemon assistance.
Primary owns the readiness decision for its Daemon session. Bootstrap reads that decision
through the shell-only Provider after its optional startup attempt. Companion setup uses
the ready session when the saved intent calls for it.
[First install idea](../idea/first-install.md) · [Bootstrap implementation](../implementation/bootstrap-helper.md)

<a id="companion-setup-intent"></a>
<a id="companion-设置意图"></a>

### Companion setup intent

Primary owns the persisted setup intent. New records start as `PENDING`. When the installer
specifies `installCompanion: false`, Primary saves `MANUAL_ONLY` before starting its Daemon
session. A settled record keeps its intent across redeployment. Records with the field absent
are read as `DONE`.

| Intent | Behavior |
| --- | --- |
| `PENDING` | Primary schedules at most one automatic setup request per process after a successful Daemon handshake. It saves `DONE` only for an empty failure list on the same ready attachment while the record is still pending. Failure, an uncertain reply or process death leaves the intent pending. |
| `DONE` | Setup is complete. If Companion is removed externally, a user can request setup again. |
| `MANUAL_ONLY` | Setup requires an explicit user request. Primary persists this intent before requesting Companion removal, independently of the package's actual installation state. |

When the user selects **Install and connect** on Network or Maintenance, Primary saves
`PENDING` and runs setup on the ready Daemon session. Primary verifies that session through
the write that confirms setup. Once Primary saves `DONE`, the foreground window can start the
direct connection even if Daemon exits or restarts. The offer expires if another operation
starts, a peer connects, or the window stops receiving offers. An existing grant also
suppresses the offer. Automatic setup offers a connection only for a first installation.
Background completion saves the result without queuing a launch.

Primary records Companion installation from Daemon's Main User package readback or an
authenticated live connection. If the package is present but setup fails, Primary keeps the
setup intent pending and offers reinstall. Losing the connection leaves the record available
for Dock settings. When Daemon attaches or the user refreshes Settings, Primary can check
the package while disconnected. Confirmed absence clears the record and changes Home mode to Off.
[Companion idea](../idea/companion.md) · [App implementation](../implementation/app.md) · [State implementation](../implementation/state.md)

<a id="companion-setup"></a>
<a id="companion-设置"></a>

### Companion setup

Primary submits one operation on a session that has delivered policy. Daemon owns the exclusive
Main User setup window, including ordering, validation and cleanup. It pauses regular policy
reconciliation and serializes setup with update and removal.

```mermaid
flowchart LR
  Primary["Primary · PENDING"] --> Setup["Daemon · Exclusive setup"]
  Setup --> Recovery["Recover prior journal and record the baseline"]
  Recovery --> Install["Register, install and verify in Main User"]
  Install --> Cleanup["Restore temporary state and resume reconciliation"]
  Cleanup --> Result{"Setup result"}
  Result -->|Success| Done["Primary records installation and marks setup DONE"]
  Result -->|Failure with package present| Installed["Primary records installation and keeps setup PENDING"]
  Result -->|Failure without confirmation| Unknown["Primary preserves the installation record and keeps setup PENDING"]
```

> Primary tracks package installation separately from setup completion so a failed attachment can offer reinstall.

Daemon checks the Main User package and version, the tekit catalogue row, accessibility
and the Assistant entry point. Regular policy reconciliation
handles the USB debugging and Bluetooth helper policy rows, DocumentsUI and persistent app
entries. Completed package installs and row writes persist on setup failure. A user can retry
setup once the Primary session is ready. Companion verifies local management authority when
connecting. Its Main User owner and active admin are prerequisites for that connection.
[Daemon implementation](../implementation/daemon.md) · [Installation implementation](../implementation/installation.md)

<a id="forced-offline-recovery"></a>
<a id="设置窗口的故障恢复"></a>

### Recovery after setup interruption

Daemon records the Private DNS and OEM service recovery baseline before making temporary writes.
The setup window checks the device's current VPN protections. Restoration is part of the setup
result. On the next setup request, Daemon recovers and clears any previous journal before opening
a new window. A failed restore, write or clear is reported as setup failure. Daemon resumes
regular policy reconciliation from the received policy and actual Companion installation state
during cleanup.
[Daemon implementation](../implementation/daemon.md) · [VPN implementation](../implementation/vpn-runtime.md)

<a id="activation"></a>
<a id="激活策略与入口"></a>

## Activation and Main User entry points

Daemon startup checks system UID 1000, a valid target user ID, Android's Main User managed
profile list and the matching work profile pointer before attempting the instance lock or
handoff. A replacement rechecks the profile and pointer after announcing itself, before
asking the holder to exit. Every instance checks both again under the lock before serving.
Each App session independently checks the compiled product version.

Daemon confirms Activation by connecting back to the App. Companion checks for a valid selected
Managed Profile, a connected accessibility service, an unlocked screen and confirmed Daemon
absence. The current boot must be unsuppressed, and Companion must have made no attempt in the
current boot and installation period. Before recording an attempt, Companion checks that its live
snapshot says automatic Activation is on. It skips the attempt if the preference is off or the
snapshot is absent.

Boot and unlock, accessibility connection, Daemon disconnect and the Companion launcher can
trigger these checks. Primary's boot path watches the VPN core. Daemon can wake either app
instance through its bridge Provider. Android provides no startup order between the two users.
Explicitly stopping Daemon attempts to suppress automatic Activation for the current boot and
continues even if the marker write fails.

Primary's status page offers manual Activation for its Managed Profile. Bootstrap, update and
restart can also start Daemon for that target. Manual Activation, hot restart, update and both
removal operations run independently of boot suppression. Companion's automatic path alone
records automatic attempts.
[Activation idea](../idea/activation.md) · [App implementation](../implementation/app.md) · [Daemon implementation](../implementation/daemon.md)

<a id="device-policy-and-main-ensure"></a>
<a id="main-user-策略收敛"></a>

### Main User policy reconciliation

Primary derives device policy from the saved configuration. Daemon retains the policy for the
current process and reconciles it when Companion is installed in Main User. The loop maintains
accessibility, the Assistant entry point, USB debugging and
Bluetooth helper policy rows, DocumentsUI and persistent app entries. Primary requests the
Assistant assignment when Dock is set to Home and Companion installation is confirmed. Daemon
clears tekit's assignment when the policy disables it. Failures are logged per item, and the
remaining checks continue. Daemon reports Main User accessibility configuration to Primary.
Each app reads and manages its own user's VPN policy.
[Daemon implementation](../implementation/daemon.md) · [VPN implementation](../implementation/vpn-runtime.md)

<a id="permission-lifecycle"></a>
<a id="权限生命周期"></a>

### Permission lifecycle

Bootstrap configures deployment grants at initial installation and reinstall in the Managed Profile.
Reinstallation also restores grants such as storage and install-source authorization when Android
allows them. Daemon maintains Main User permissions and settings within its scope. For example,
Android can remove Companion's accessibility service from the enabled list after a force stop.
Primary can request configuration repair from Daemon. The connection to Companion reports
whether the service is bound. A configured service can lose its binding while Android's settings
stay intact.
[Deployment grants](../implementation/bootstrap-helper.md#部署授权) · [Permission maintenance](../implementation/app.md#运行时权限维护) · [VPN policy](#vpn)

<a id="system-entry"></a>
<a id="系统入口和-ux"></a>

### System entry points

Primary's launcher opens Settings. In Home mode, Main User's launcher and Assistant can open
Primary's Dock through Companion. A launcher tap opens connection status if the connection
is unavailable or Primary declines the request. An unsuccessful Assistant request closes quietly.
Companion checks local authority and live Primary preferences
and sends one command. Primary checks its authority, the caller, the grant, the connection and
its saved Dock mode and installation record before starting Dock in its Managed Profile. The
Main User launcher also requests automatic Activation under its own eligibility checks.

Overlay mode uses Android overlay permission to show the floating shortcut in the Managed Profile.
Android Files also exposes Primary's Dock shortcut when the profile is eligible. Off disables the
Home and overlay entry points. The Dock app grid works without Daemon. Recent tasks, usage history
and task actions belong to the current ready attachment, and its cards disappear when that
attachment ends.
[UX implementation](../implementation/ui.md) · [Bridge implementation](../implementation/bridge.md)

<a id="vpn"></a>
<a id="vpn-与重写"></a>

## VPN and rewriting

Primary owns the single product switch, configuration, rules, rewriter and core. Each App reads,
sets and withdraws tekit Always-on VPN and Lockdown through Android in its own user and checks
local VPN permission. If Android has selected another Always-on package, the App preserves that
selection and shows its status. When VPN is wanted, each app can open Android's local consent
or VPN settings when recovery is needed. Primary can run its own TUN and core after unlock and
local authorization. The core applies the rewrite and proxy rules to traffic. Primary saves switch
changes directly and shows a reminder to stay on the Boot Network while VPN is off.

Android can start the VPN service independently of the app's startup watcher. Each runtime
supplies a live check for its local service. Primary requires a settled, enabled switch and
current management authority. Companion requires an active connection reporting that VPN is
enabled and the core is ready. Both services require the local Android policy to be ready.
The watchers can restore policy while the services are stopped.

Companion reads the switch from its live Primary preferences and receives core readiness through
the same connection. With the switch on and core ready, Companion creates the Main User TUN
and delivers a copy of its file descriptor. Core acknowledges the mount of its second
inbound. Companion answers owner lookups only for the TUN that Core has mounted. When the
session ends, Core removes the second inbound. A replacement peer can supply a TUN while
a read from the previous peer is pending.

When the switch goes off, Primary saves and publishes that value, stops its local
service and attempts to withdraw its local VPN policy. Companion withdraws its policy when
live preferences report off. When those preferences are absent, Companion stops forwarding
and Android's configured Lockdown can limit Main User networking.
[VPN idea](../idea/vpn.md) · [VPN implementation](../implementation/vpn-runtime.md) · [Rewriter implementation](../implementation/rewriter-runtime.md)

<a id="oem-catalogue-and-application-list"></a>
<a id="mdm-目录与应用安装"></a>

## App installation and the MDM catalogue

**My Apps** lists non-system Managed Profile apps other than tekit. Primary uses the full
package inventory to confirm removal, including packages excluded from the list.
For installation, Primary uses the selected target to inspect the APKs, check the installed
version and choose split defaults. **Outside Apps** shows the
Main User packages Primary tracks and their registration and installation status. **System Apps**
shows OEM catalogue entries outside the tracked scope. The OEM Provider owns catalogue rows,
and the Main User package service owns installation status.

Primary owns the tracked scope, install claims and review. App list sync obtains the data for the
device model and authorized account. Daemon plans against the live catalogue, recomputes the
selected changes after review, applies them and requests refresh. Login or fetch failure leaves
the catalogue as it was. A batch can succeed in part and be reviewed again. The catalogue sync
keep set protects rows for tracked installs, MDM scope and unresolved install claims.

Main User registration, installation, catalogue deletion and uninstall update separate states.
Outside Apps and System Apps installation requires a catalogue row matching the package name
and version. Results come from Main User package service readback. System Apps uses the
download address from the row and keeps that row after uninstall. Outside Apps uninstall settles
the installation record, while catalogue deletion settles the tracked registration scope.
The tekit package follows its own setup, update and removal paths.
[MDM idea](../idea/mdm.md) · [MDM implementation](../implementation/mdm.md) · [Installation implementation](../implementation/installation.md)

<a id="own-row-install-whitelist-and-catalogue-refresh"></a>
<a id="tekit-目录行安装白名单与刷新"></a>

### tekit catalogue row, install allowlist and refresh

The tekit catalogue row is the Main User registration. Companion setup uses metadata from the
Primary session to register the APK it installs. Companion removal deletes that row. Catalogue
sync excludes `app.tekit` from planning and applies only the selected changes. Primary updates
leave the registration intact. The Provider reports registration and the Main User package
service reports the installed version.

The install allowlist belongs to the installation operation. Primary writes the entry for its
Managed Profile app installations through Daemon and for tekit updates. Daemon writes entries for
its Main User installation operations. Operations that make MDM-visible changes explicitly request
catalogue refresh. Framework and Bootstrap installers own their package operations; the Managed
Profile app install handler relies on Primary's allowlist entry. Refresh provides no completion
signal, so later Provider reads establish the observed catalogue state.
[MDM implementation](../implementation/mdm.md) · [Installation implementation](../implementation/installation.md)

<a id="display"></a>
<a id="main-user-显示密度"></a>

## Main User display density

Primary serializes trial, confirm and cancel commands. It saves the trial record before
requesting the density change and binds the trial to that Daemon attachment. The UI shows
the trial result and countdown. Confirmation keeps the target density. Successful cancellation
clears the target and trial record. An uncertain reply leaves the record available for recovery.

Daemon measures the baseline in Main User, applies the density and owns the trial clock. It
rolls back an unconfirmed trial on cancellation, timeout or shutdown. The density change is
visible when Main User comes to the foreground.
[Daemon implementation](../implementation/daemon.md) · [UX implementation](../implementation/ui.md)

<a id="installation-update"></a>
<a id="安装更新"></a>

## Installation update

Primary accepts one update at a time. It verifies the candidate against its installed signing
identity and rejects a lower Android version code or product version. It saves the target
product version, Android version code and APK digest before dispatch. The saved target
blocks a second submission until Primary confirms the result or records a failure. Daemon
requires the fixed Android metadata and installs the APK in the selected Managed Profile.
It reads back the installed metadata and APK contents before scheduling a
replacement from that APK for the same profile. Companion installation and its catalogue
registration belong to their own operations.

Primary compares its running product version, the installed Android version code and the base APK
digest with the saved target. These checks work even if Android replaces the app process before
the Daemon reply arrives. The App and Daemon check the product version during their next
handshake.
[Update idea](../idea/update.md) · [Installation implementation](../implementation/installation.md)

<a id="main-side-removal"></a>
<a id="main-user-侧移除"></a>

## Companion removal

Primary saves `MANUAL_ONLY` before it requests removal. Removal requires that Main User's
Always-on VPN selection be unset or point to another package. In its exclusive Main User
operation, Daemon stops policy reconciliation, restores the system values it manages, clears
tekit's helper policy rows and registration as applicable,
uninstalls Companion and checks package absence. An already absent Companion can take the same
cleanup path. Primary, the Managed Profile, Daemon and other apps and catalogue rows remain.

If cleanup or uninstall fails, Daemon attempts to resume reconciliation and, when the package
is not confirmed absent, restore the captured tekit registration and allowlist entry. Success
requires cleanup and package absence. For an uncertain reply, the UI directs the user to check
Android settings before retrying.
[Removal implementation](../implementation/removal.md)

<a id="managed-profile-deletion"></a>
<a id="managed-profile-删除"></a>

## Managed Profile deletion

Primary asks Daemon to delete its fixed target. Daemon performs target preflight, calls Android
and uses bounded user-state reads to verify absence. After confirming absence, it clears the
matching work profile pointer and starts shutdown. An
already absent target takes the same cleanup and shutdown path when allowed by the pointer check.
Failed preflight or an unconfirmed deletion leaves Daemon serving. Android can end Primary with
the profile before the reply arrives.

Companion, its catalogue row and its install allowlist entry remain. The loss of Primary puts
Companion in its idle state. To remove both installations through the product, remove Companion
first. If profile deletion happens first, Android settings supplies Companion's uninstall entry.
Both product operations require a ready Daemon session.
[Removal idea](../idea/removal.md) · [Removal implementation](../implementation/removal.md)

<a id="failure-boundaries-and-limits"></a>
<a id="失败边界与平台验证"></a>

## Failure boundaries and platform verification

- **Android 9 AOSP (API 28) is the first smoke matrix.** It covers deployment and the real
  Settings receipt, management gates, local install outcomes, the Companion connection,
  VPN policy and TUN handoff. The deployment fixture leaves OEM reinstall preparation as a no-op.
  A Debug process running as UID 1000 checks version rejection and the deployed Primary's
  session readiness with simulated policy and setup handlers. A separate test checks lock handoff and local setup dispatch
  with synthetic sessions and in-memory device operations. [Emulator implementation](../implementation/emulator.md)
- **OEM services define the boundary for platform-specific operations.** Catalogue calls,
  engineering-mode Activation and OEM policy outputs depend on the target services.
  An unavailable required service fails the operation. Device scenarios for the fixed user scopes
  also include removal and profile deletion confirmation, automatic Activation and display
  trials while Main User is in the foreground.
