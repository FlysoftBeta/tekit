# VPN

Primary owns the saved VPN switch, configuration and core. Companion can forward Main User traffic to the same core, so both Android users use Primary's configuration and rules. Android manages Always-on VPN and Lockdown separately in Main User and the Managed Profile.

```mermaid
flowchart LR
  connect["Connect Companion in Primary"] --> sharing["Status sharing grant for saved preferences"]
  connect --> session["Separate grant for the cross-profile VPN session"]
  switch["Primary's saved VPN switch"] --> inner["Managed Profile VPN"]
  switch --> session
  session --> outer["Main User VPN"]
  inner --> core["Primary VPN core"]
  outer --> forwarder["Companion forwarder"]
  forwarder -->|"Main User traffic"| core
  core -->|"Main User connection owner lookup"| forwarder
```

> **Intent** Use one switch and one traffic-processing core for both users, with Android enforcing VPN policy in each user.

<a id="开启与连接"></a>

## Turn on the VPN and connect Companion

Primary can run VPN for the Managed Profile on its own. Each side uses its local Android management authority to configure Always-on VPN and Lockdown and requires Android VPN authorization. If Android has another Always-on VPN provider selected, that choice takes precedence.

On Primary's Network page, tap **Connect Companion** (连接 Companion) to share Primary's saved preferences and connect the cross-profile VPN session. Each grant can be revoked independently. The action preserves the saved switch. Main User forwarding requires a ready Primary core, a live VPN session and management authority on both sides. When connection owner lookup is enabled, Companion resolves Main User connection owners and Primary resolves Managed Profile connection owners. Unavailable lookups leave the owner unknown.

<a id="关闭与断开"></a>

## Turn off the VPN or disconnect

When the switch is off, Primary tries to clear tekit's VPN policy in the Managed Profile and stops the service. Companion does the same in Main User after receiving the off value through the live session. If the session ends, Companion stops forwarding and Primary drops the Main User traffic path. Android retains Main User's configured policy, so Lockdown may block network access while forwarding is unavailable.

[Companion connection](companion.md#connect-companion) · [VPN runtime](../implementation/vpn-runtime.md) · [Cross-profile bridge](../implementation/bridge.md#cross-profile-vpn-session)
