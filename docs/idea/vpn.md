# VPN

Primary owns the saved VPN switch, configuration and core. Companion can forward Main User traffic to the same core, so both Android users use Primary's configuration and rules. Android manages Always-on VPN and Lockdown separately in Main User and the Managed Profile.

```mermaid
flowchart LR
  connect["Connect Companion in Primary"] --> bridge["Companion connection"]
  switch["Primary's saved VPN switch"] --> inner["Managed Profile VPN"]
  switch --> outer["Main User VPN"]
  bridge -->|"Live preferences and core readiness"| outer
  inner --> core["Primary VPN core"]
  outer --> forwarder["Companion forwarder"]
  forwarder -->|"Main User traffic"| core
  core -->|"Main User connection owner lookup"| forwarder
```

> **Intent** Use one switch and one traffic-processing core for both users, with Android enforcing VPN policy in each user.

<a id="开启与连接"></a>

## Turn on the VPN and connect Companion

Primary can run VPN for the Managed Profile on its own. Android checks the selected Always-on provider, Lockdown and VPN authorization in each user. Another selected VPN provider takes precedence. [Permission and policy recovery](../implementation/permissions.md)

On Primary's Network page, tap **Connect Companion** (连接 Companion) and use Primary's VPN switch to turn VPN on or off. Main User forwarding follows the live switch and core readiness. When connection owner lookup is enabled, each role resolves connections in its own Android user. Unavailable lookups leave the owner unknown.

If automatic policy recovery cannot finish, the Network page can open Android consent or VPN Settings in the local user.

<a id="关闭与断开"></a>

## Turn off the VPN or disconnect

Primary saves the switch change as soon as you make it. When the switch is off, Primary reminds you to stay on the Boot Network. Both sides stop the service and attempt to clear tekit's Android VPN policy. When Companion is disconnected, forwarding stops and Android can continue enforcing configured Lockdown. Use the local VPN Settings link if automatic clearing is unavailable.

[Companion connection](companion.md#connect-companion) · [VPN runtime](../implementation/vpn-runtime.md) · [Cross-profile bridge](../implementation/bridge.md#preference-sync-and-vpn-forwarding)
