# Permission and policy recovery

Android owns grants, management identities and policy separately from tekit's saved intent. Each runtime checks the current Android state in its own user. A valid grant or policy is used as it stands. When repair is needed, the runtime tries the applicable local API with authority it already holds, then a ready Daemon with the supported system operation, then the relevant Android Settings or consent screen. An unavailable step is skipped. The app confirms the Android outcome before declaring recovery or starting a dependent service. Both VPN watchers call [`VpnPolicyRecovery`](../../app/src/main/kotlin/app/tekit/permissions/VpnPolicyRecovery.kt). The manual settings entry points use [`AndroidPermissionSettings`](../../app/src/main/kotlin/app/tekit/permissions/AndroidPermissionSettings.kt).

Primary is the Profile Owner of the selected Managed Profile. Companion is an ordinary app in Main User. An Android grant in one user applies in the other only where the platform defines that scope. Missing Primary ownership is a deployment problem. Bootstrap must establish the owner and active admin before Primary can assemble its runtime. Android Settings and Daemon recovery operate within the identity and policy Android grants them.

## Recovery routes

| Permission or policy | Check and automatic recovery | Manual or deployment recovery |
| --- | --- | --- |
| Primary Profile Owner and active admin | Primary checks the selected profile, its owner and active admin, and access to local VPN policy. | Use managed deployment through Bootstrap. A failed role check opens read-only reinstall guidance. [Role selection](app.md#management-checks) · [Profile deployment](bootstrap-helper.md) |
| VPN authorization, Always-on VPN and Lockdown | Each role rechecks local Android VPN policy and existing consent. Primary uses `DevicePolicyManager` as Profile Owner. If the local path cannot finish, an available Daemon can request the live system VPN policy for the caller's fixed Android user. The request applies only to tekit and preserves another selected provider. Companion requests changes only for the live intent received from Primary. | The local VPN page offers Android consent or VPN Settings when applicable. Companion can also open VPN Settings after disconnecting. A successful consent prompts fresh policy and intent checks. [VPN service lifecycle](vpn-runtime.md) |
| Main User accessibility configuration | Daemon's Main User policy pass and Primary's **Repair permissions** request check the service entry and enabled flag. Companion reports the service binding separately. A repair of configuration does not settle a missing binding when the settings already agree. | From Companion, open Android Accessibility Settings when the service needs attention. Android owns service binding. [Accessibility status](ui.md#inspect-status-activate-daemon-or-repair-accessibility) |
| Managed Profile overlay | Primary reads `Settings.canDrawOverlays` for the floating Dock. It hides the overlay whenever the grant is missing. | Open Android's overlay settings from the Device page. When Android grants access, the overlay observer reevaluates the current Dock mode. [Dock entry points](ui.md#open-dock-from-assistant) |
| Storage and install-source access | Bootstrap provisions and verifies the supported grants in the Managed Profile. Primary checks actual access when starting the file picker or processing the Android installer result. | The app directs the user to Bootstrap for missing deployment grants. Android's install restrictions and installer confirmation determine whether the package can be installed. [Installation](installation.md) |
| Cross-profile URI read grant | Companion restores a saved Android grant for the currently selected Primary and verifies it on live requests. | Run **Connect Companion** in Primary to grant access again. [Cross-profile handoff](bridge.md#cross-profile-handoff) |

### VPN policy and authorization

An existing VPN grant satisfies the authorization check. When writing policy, use the platform owner or live system VPN interface that applies Always-on and Lockdown. Android 9 stores the selected package and Lockdown in Secure settings for loading its VPN controller. `WRITE_SECURE_SETTINGS` can change the stored strings but does not update the live controller or network enforcement. The app treats policy and `VpnService.prepare` authorization as distinct checks. On disconnect, Companion stops forwarding. If Lockdown is still configured, Main User networking can remain blocked until forwarding resumes or the user changes the policy. [Android policy primitive](../primitives/05-state.md#57-devicepolicymanager-vpn-策略) · [Android 9 VPN controller](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/connectivity/Vpn.java) · [Android 9 system VPN API](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/ConnectivityService.java)

### Deployment grants

Bootstrap sets and verifies permitted grants after it checks the installed Primary package and Profile Owner. Failure to verify a required grant prevents the Settings startup request.

| Android 9 grant | Scope and behavior |
| --- | --- |
| `READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE` | Runtime permissions for Primary in the selected Managed Profile. [Package service implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellPermissions.kt) |
| `WRITE_SECURE_SETTINGS` | Android 9 stores this development permission at package scope. Its write authority applies to operations implemented by Settings Provider. [AOSP permission service](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/permission/PermissionManagerService.java#L1343-L1354) |
| `android:write_settings` and `android:activate_vpn` | AppOps scoped to the installed Primary UID and package. [AppOps implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellAppOps.kt) |
| `android:request_install_packages` | Bootstrap verifies source access when policy permits. Under `DISALLOW_INSTALL_UNKNOWN_SOURCES` or `DISALLOW_INSTALL_APPS`, it preserves the current AppOp and continues deployment. Android controls installer confirmation. [Managed Profile installation](installation.md#域内安装与卸载) |

[Daemon and Companion dependencies](../architecture/README.md#daemon-dependencies)
