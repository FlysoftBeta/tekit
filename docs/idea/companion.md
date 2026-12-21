# Companion setup and connection

Companion lives in Main User. It needs live preferences from Primary to open Dock, attempt automatic Activation and forward Main User VPN traffic.

```mermaid
flowchart LR
  primary["Primary"] -->|"Set up Companion"| daemon["Daemon installs and configures Companion"]
  daemon --> companion["Companion in Main User"]
  primary -->|"Connect Companion"| companion
  companion --> prefs["Read Primary's saved preferences"]
  prefs --> dock["Open Primary Dock in Home mode"]
  prefs --> auto["Check automatic Activation"]
  prefs --> vpn["Forward Main User traffic"]
```

> **Intent** Set up Companion through Daemon, then connect directly to Primary to enable Companion's product functions.

<a id="何时设置"></a>
<a id="如何完成"></a>

## Set up Companion in Main User

Primary requests pending setup automatically when Daemon connects and receives device policy. Daemon installs or configures Companion and checks its Main User accessibility configuration, tekit Assistant assignment and automatic Activation setting. Removing Companion through Maintenance makes setup manual until you request it again.

Companion requires an active tekit Device Owner or Profile Owner in Main User with access to the local VPN policy. Android assigns that role separately from package installation. Setup requires a matching Daemon session for Companion, so installing the package alone can leave setup pending. If management access is missing, Companion shows read-only reinstall guidance. [Setup in Maintenance](../implementation/ui.md#update-tekit-set-up-companion-or-remove-an-installation)

## Connect Companion

Keep Primary's Settings open during first setup so it can connect Companion as soon as installation succeeds. To connect later, tap **Connect Companion** (连接 Companion) on Primary's Network page. Android opens Companion in Main User. Companion accepts the handoff and reads Primary's saved preferences over the same connection without another tekit prompt. If the connection drops, Companion retries while it retains access.

Network shows installation and connection separately. A disconnected Companion can still be installed. If Companion is missing or broken, choose **Install and connect** or **Reinstall and connect** on Network or Maintenance when Daemon is ready. Keep Settings in the foreground so it can open the connection after setup succeeds. If you leave Settings, use **Connect Companion** when you return.

Primary can confirm Companion through setup or this live connection. With Companion confirmed and Daemon ready, choose Home as the Dock opening mode to request the Main User Assistant assignment. In Home mode, the Main User launcher or Assistant can open Primary's Dock through the connection while Daemon is offline. The Dock app grid stays available, and its recent cards, snapshots and task actions require a ready Daemon.

Main User forwarding follows Primary's saved VPN switch and requires a ready Primary core and local Android VPN policy and permission. Either side can disconnect. When live preferences are unavailable, Companion stays idle and stops any active forwarding. [Dock](../implementation/ui.md#open-dock-from-assistant) · [Network UI](../implementation/ui.md#network-ui) · [VPN](vpn.md)

<a id="查看域内保存的偏好"></a>

## View saved preferences from Main User

Open the preference view from Companion's Main User VPN page to read Primary's saved automatic Activation and VPN switch values. If the connection or selected work profile is unavailable, Companion reports that it cannot read the values.

Before an automatic Activation attempt, Companion checks the Main User mirror and the live automatic Activation preference from Primary. This check also runs with the page closed. [Preference view](../implementation/ui.md#profile-status-sharing-ui) · [Activation](activation.md)

Companion's local status shows whether Android has configured and bound its accessibility service. Primary can see the binding through the same connection even when Daemon is offline. If the connection drops, Primary shows the binding as unknown and keeps its installation record.
