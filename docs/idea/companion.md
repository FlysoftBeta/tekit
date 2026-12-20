# Companion setup and connection

Companion lives in Main User. It provides the Assistant entry to Primary's Dock, automatic Activation, Main User VPN forwarding and a read-only view of Primary's shared preferences.

```mermaid
flowchart LR
  primary["Primary"] -->|"Set up Companion"| daemon["Daemon installs and configures Companion"]
  daemon --> companion["Companion in Main User"]
  primary -->|"Start sharing"| status["Read saved preferences"]
  primary -->|"Connect Companion"| status
  primary -->|"Connect Companion"| vpn["Forward Main User traffic"]
  status --> companion
  vpn --> companion
```

> **Intent** Set up the Main User app through Daemon, then connect it directly to Primary for shared preferences and VPN forwarding.

<a id="何时设置"></a>
<a id="如何完成"></a>

## Set up Companion in Main User

Primary requests pending setup automatically when Daemon connects and receives device policy. Daemon installs or reconfigures Companion and checks its Main User accessibility service, Assistant entry and automatic Activation setting. Use Primary's Maintenance page to retry setup, reinstall a missing Companion or reconfigure it. Removing Companion through Maintenance makes setup manual until you request it again.

Companion requires an active tekit Device Owner or Profile Owner in Main User with access to the local VPN policy. Android assigns that role separately from package installation. Setup requires a matching Companion session, so installing the package alone can leave setup pending. If management access is missing, Companion shows read-only reinstall guidance. Opening Primary's Dock from Assistant also requires Daemon. [Setup in Maintenance](../implementation/ui.md#update-tekit-set-up-companion-or-remove-an-installation)

## Connect Companion

On Primary's Network page, tap **Connect Companion** (连接 Companion). Primary establishes status sharing or reuses its active grant, then connects the VPN channel for Main User forwarding and connection owner lookup. Companion accepts a new status grant after reading both saved preferences. If that read fails, the connection stops before the VPN handoff and you can retry in Primary. Primary uses Android's parent-profile forwarder for both handoffs. If it cannot identify a unique forwarder, the handoff stops. Companion accepts the grants without another tekit prompt.

Both channels work while Daemon is offline and either grant can be revoked independently. A failed VPN handoff leaves accepted status sharing available. Connecting keeps Primary's saved VPN switch at its current value. Main User forwarding follows that switch and requires the Primary core, the live VPN channel and Android's local VPN policy and permission. [Network UI](../implementation/ui.md#network-ui) · [VPN](vpn.md)

<a id="查看域内保存的偏好"></a>

## View saved preferences from Main User

Tap **Start sharing** (开始共享) on Primary's status sharing page to open Companion's read-only view of Primary's saved automatic Activation and VPN preferences. Companion also links to this view from its Main User VPN page. If the selected work profile is locked or unavailable, Companion shows that it cannot read the values.

Before an automatic Activation attempt, Companion checks the enabled Main User mirror and uses the same grant to verify that Primary's saved preference is on. This check runs with the page closed. Revoking status sharing blocks future automatic attempts. [Status sharing UI](../implementation/ui.md#profile-status-sharing-ui) · [Activation](activation.md)
