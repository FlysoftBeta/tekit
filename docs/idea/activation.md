# Daemon Activation

Activation starts Daemon for the selected Managed Profile. Companion can do this automatically from Main User. Primary offers manual Activation from its Status page. Daemon confirms readiness by connecting to Primary.

```mermaid
flowchart LR
  primary["Primary saves the automatic Activation preference"] --> mirror["Daemon updates the Main User mirror"]
  primary -->|"Fresh read through status sharing"| auto["Companion checks that both values are on"]
  mirror --> auto
  auto --> daemon["Start Daemon for the selected Managed Profile"]
  manual["Manual Activation in Primary"] --> daemon
  first["Bootstrap"] --> daemon
  update["Install an update"] --> daemon
  daemon --> ready["Daemon connects to Primary"]
```

> **Intent** Let the user control automatic Activation from Primary, even while Daemon is offline, and see when Daemon is ready.

<a id="自动与手动入口"></a>

## Automatic and manual Activation

Primary owns the **Automatic Activation** (自动激活) setting. You can turn it off while Daemon is offline. Turning it on requires a ready Daemon. Daemon updates the Main User mirror alongside its other device policy.

Before each automatic attempt, Companion requires an enabled Main User mirror and a fresh, authorized [status sharing](companion.md#view-saved-preferences-from-main-user) read confirming that Primary's saved preference is on. If either value is off or unavailable, Companion skips the attempt. Revoking the sharing grant blocks future attempts. Turning the setting off in Primary blocks the next check even if the mirror is on.

Companion can check after unlock, when Android connects its accessibility service, when Daemon disconnects or when the user opens Companion. Automatic Activation requires an unlocked screen, a connected accessibility service, a selected Managed Profile and confirmation that Daemon is absent. A reboot or app replacement starts a new cycle with at most one automatic attempt.

Primary offers **Manual Activation** (手动激活) while it has Android management authority. The action targets Primary's Managed Profile and works regardless of the automatic setting. If Primary loses management authority, its entry point shows read-only reinstall guidance.

<a id="启动和停止的边界"></a>

## Start and stop

Bootstrap attempts to start Daemon after Primary confirms readiness. Installing an update requests a replacement Daemon for the same Managed Profile. When the user stops Daemon, Daemon attempts to suppress automatic Activation until the next boot. Stopping continues if saving that setting fails.

Managed Profile app operations and VPN can work with Daemon offline.

[Daemon dependencies](../architecture/README.md#daemon-dependencies) · [First install](first-install.md) · [Companion setup](companion.md) · [Installing an update](update.md) · [Removal](removal.md)
