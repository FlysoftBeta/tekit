# Companion setup and connection

Companion lives in Main User. It needs live preferences from Primary to open Dock, attempt automatic Activation and forward Main User VPN traffic.

```mermaid
flowchart LR
  primary["Primary"] -->|"Set up Companion"| daemon["Daemon installs and configures Companion"]
  daemon --> companion["Companion in Main User"]
  primary -->|"Connect Companion"| companion
  companion --> prefs["Read Primary's saved preferences"]
  prefs --> dock["Open Primary Dock"]
  prefs --> auto["Check automatic Activation"]
  prefs --> vpn["Forward Main User traffic"]
```

> **Intent** Set up Companion through Daemon, then connect directly to Primary to enable Companion's product functions.

<a id="何时设置"></a>
<a id="如何完成"></a>

## Set up Companion in Main User

Primary requests pending setup automatically when Daemon connects and receives device policy. Daemon installs or reconfigures Companion and checks its Main User accessibility service, Assistant entry and automatic Activation setting. Use Primary's Maintenance page to retry setup, reinstall a missing Companion or reconfigure it. Removing Companion through Maintenance makes setup manual until you request it again.

Companion requires an active tekit Device Owner or Profile Owner in Main User with access to the local VPN policy. Android assigns that role separately from package installation. Setup requires a matching Daemon session for Companion, so installing the package alone can leave setup pending. If management access is missing, Companion shows read-only reinstall guidance. [Setup in Maintenance](../implementation/ui.md#update-tekit-set-up-companion-or-remove-an-installation)

## Connect Companion

On Primary's Network page, tap **Connect Companion** (连接 Companion). Android opens Companion in Main User to establish the direct connection. Companion accepts it without another tekit prompt. You can retry from Primary if the handoff fails.

The live connection lets the Main User launcher or Assistant open Primary's Dock while Daemon is offline. The local app grid is available offline. Recent tasks, usage history, snapshots and task actions require Daemon. Main User forwarding follows Primary's saved VPN switch and requires a ready Primary core and local Android VPN policy and permission. Either side can disconnect. When live preferences are unavailable, Companion stays idle and stops any active forwarding. [Dock](../implementation/ui.md#open-dock-from-assistant) · [Network UI](../implementation/ui.md#network-ui) · [VPN](vpn.md)

<a id="查看域内保存的偏好"></a>

## View saved preferences from Main User

Open the preference view from Companion's Main User VPN page to read Primary's saved automatic Activation and VPN switch values. If the connection or selected work profile is unavailable, Companion reports that it cannot read the values.

Before an automatic Activation attempt, Companion checks the Main User mirror and the live automatic Activation preference from Primary. This check also runs with the page closed. [Preference view](../implementation/ui.md#profile-status-sharing-ui) · [Activation](activation.md)
