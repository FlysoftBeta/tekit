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

Primary can run VPN for the Managed Profile on its own. Each side uses its local Android management authority to configure Always-on VPN and Lockdown and requires Android VPN authorization. If Android has another Always-on VPN provider selected, that choice takes precedence.

On Primary's Network page, tap **Connect Companion** (连接 Companion) and use Primary's VPN switch to turn VPN on or off. Main User forwarding requires live Primary preferences with the switch on, a ready Primary core and management authority on both sides. When connection owner lookup is enabled, Companion resolves Main User connection owners and Primary resolves Managed Profile connection owners. Unavailable lookups leave the owner unknown.

When the local VPN needs authorization or configuration, the Network page can open Android's consent dialog or VPN settings in that user. Companion offers recovery while it can read the enabled VPN preference from Primary.

<a id="关闭与断开"></a>

## Turn off the VPN or disconnect

Primary saves the switch change as soon as you make it. When the switch is off, Primary reminds you to stay on the Boot Network, tries to clear tekit's VPN policy in the Managed Profile and stops the service. Companion does the same policy and service cleanup in Main User when its live preferences report off. When those preferences are unavailable, Companion stops forwarding. Companion writes VPN policy only with live preferences, so configured Lockdown may block network access while the connection is down.

[Companion connection](companion.md#connect-companion) · [VPN runtime](../implementation/vpn-runtime.md) · [Cross-profile bridge](../implementation/bridge.md#preference-sync-and-vpn-forwarding)
