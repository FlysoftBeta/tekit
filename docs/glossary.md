# tekit glossary

## App and entry points

| Term | Meaning |
| --- | --- |
| App | The `app.tekit` application. The Managed Profile and Main User share the package identity and code, and Android tracks installation state per user. |
| UX | Primary provides settings, app management, Dock and status pages. Companion provides the Assistant entry point, the Main User VPN page and a read-only view of Primary's saved preferences. |
| Bootstrap (首次安装引导) | The host-initiated deployment entry point. It installs Primary in the selected work profile. If the pointer is absent, Bootstrap asks Android to create a profile and saves its ID before installing Primary. Bootstrap reports the Daemon startup attempt separately. |
| Activation (激活) | Starts Daemon for the selected work profile and uses its connection back to the app to confirm readiness. Companion's automatic path requires an enabled Main User mirror and a live snapshot with Primary's “自动激活” preference set to on. |

## Android users and management identities

| Term | Meaning |
| --- | --- |
| Main User (主用户) | Android user 0. It hosts Companion, Main User policy outputs, the OEM app catalogue and outside app installations. |
| Managed Profile (工作资料) | The Android work profile that hosts Primary. |
| Work profile pointer (工作资料指针) | The Android user ID saved by Bootstrap to identify the tekit Managed Profile. Role and bridge checks use this selection. [Work profile pointer](implementation/protocol.md#工作资料指针) |
| 域内 / 域外 | UI labels for operations in the selected Managed Profile and Main User, respectively. Android keeps package installation state and VPN configuration separately for each user. |
| Profile Owner (资料所有者) | An Android management identity scoped to a user or profile. Bootstrap registers tekit as Profile Owner of the Managed Profile. Main User management authority is granted separately. |
| Device Owner (设备所有者) | Android's device management identity. Companion's restricted entry points require Device Owner or Profile Owner in Main User and an active tekit admin component. The Assistant and VPN entry points also require local VPN policy access. |

## App roles, VPN modes and Daemon

At startup, the app's main process assembles the runtime for Primary or Companion when the role checks pass. If the pointer changes away from the current profile, open Primary product windows close and show the read-only reinstall page. [Architecture](architecture/README.md)

| Term | Meaning |
| --- | --- |
| Primary | The `PRIMARY` runtime role in the Managed Profile selected by the pointer. It requires Profile Owner, the active tekit admin component and local VPN policy access. Primary owns product state and runs the VPN core. |
| Companion | The `COMPANION` runtime role in Main User. It requires Device Owner or Profile Owner in that user, the active tekit admin component and local VPN policy access. Live preferences from Primary enable Dock navigation, automatic Activation and Main User VPN operation. |
| Unsupported | The `UNSUPPORTED` value reported by an app process without a runtime. If the main process fails its startup checks, the launcher shows the read-only reinstall page for that user. |
| VPN process mode | `VpnProcessMode` identifies the process's VPN responsibility. Primary uses `CORE`. Companion with Main User VPN authority uses `FORWARDER`. A process without VPN setup uses `DISABLED`. [VPN runtime](implementation/vpn-runtime.md) |
| Daemon | The `tekit-daemon` process serves one Managed Profile and performs system operations in its fixed Main User scope. |
| AppSession | Daemon's record of a connected app process, including its UID, user, installed build and system service connections. Daemon identifies and authorizes Primary and Companion through their respective sessions. |
| Primary's Daemon session | Primary's connection to the current Daemon Binder. Primary marks the session ready after verifying identity and status, submitting policy and reading permissions on that attachment. Bootstrap can [observe readiness](implementation/protocol.md#daemon-session-observation) for the selected profile. |
| Daemon instance handoff | The incoming Daemon asks the current instance to release the instance lock. The current instance exits and the incoming one starts serving after it takes the lock. App attachment checks the build version separately. |

## Cross-profile bridge

| Term | Meaning |
| --- | --- |
| Cross-profile bridge | Direct same-package communication between Primary and Companion. Android forwards a URI with read access, which Companion persists to open the bridge Binder. The connection uses the work profile pointer and operates independently of Daemon. [Cross-profile handoff](implementation/bridge.md#cross-profile-handoff) |
| Connect Companion (连接 Companion) | The action on Primary's Network page that opens the connection Companion needs for product operation. Disconnecting from either side invalidates that connection. [Network UI](implementation/ui.md#network-ui) |
| VPN forwarding | Companion supplies a copy of the Main User TUN file descriptor and resolves Main User connection owners over the Companion connection. Primary runs the core and reports the token of the mounted TUN. [Preference sync and VPN forwarding](implementation/bridge.md#preference-sync-and-vpn-forwarding) |
| Live Primary preferences | Companion's current snapshot of Primary's saved automatic Activation and VPN switch values. Companion clears the snapshot when it cannot read from Primary and stays idle while the snapshot is absent. [Preference reads](implementation/bridge.md#profile-status-sharing) |

## State and operations

| Term | Meaning |
| --- | --- |
| Product State (产品状态) | Primary's persistent configuration, intents and records, including the Companion setup intent, VPN switch and install claims. |
| Device State (设备状态) | Values observed through Android system services, settings and OEM providers, including profile existence, package installation, VPN settings and catalogue rows. |
| Runtime State (运行时状态) | State owned by a running process, such as a Daemon session, received policy, a display trial timer or a TUN lease. |
| Work profile system package keep list | System packages Bootstrap retains when creating the work profile. The initial exclusion list contains the device's system packages outside this list. |
| Install allowlist | The OEM device-wide setting `Settings.Global.install_whitelist`, which allows installation by package name. |
| Catalogue registration | Writing package metadata to the Main User OEM MDM catalogue. The registration result describes the catalogue row. Android package readback reports installation in the target user. |
| App list blocklist | Primary's saved `appListBlocklist`. Review leaves catalogue changes for these packages unchecked by default. The user can still select them. |
| Catalogue sync keep set | Package names Primary derives from managed apps, MDM scope and unresolved install claims. Daemon preserves their catalogue rows when planning a sync. |
| Companion removal (移除域外 Companion) | Clears Companion's Main User settings and registration and uninstalls it. Success requires cleanup and confirmation that the package is absent. Primary and the work profile remain. |
| Managed Profile deletion (删除工作资料) | Removes the selected work profile, including Primary and its data. After confirming absence, Daemon clears the matching pointer and automatic Activation mirror. An installed Companion remains in Main User. |

[State implementation](implementation/state.md) · [Companion removal and Managed Profile deletion](implementation/removal.md)
