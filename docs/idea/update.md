<a id="安装更新"></a>

# Installing an update

An update uses one signed APK to replace Primary in the selected Managed Profile. Maintenance shows the target product version while Primary checks the result.

```mermaid
flowchart LR
  pick["Choose the release archive or first volume"] --> verify["Check package identity, signer and version"]
  verify --> primary["Update Primary in the Managed Profile"]
  primary --> readback["Confirm the selected APK is installed"]
  readback --> restart["Request a Daemon restart from the installed APK"]
  primary --> result["Primary checks the running release and installed APK"]
```

> **Intent** Update Primary from a signed release and confirm the result even if Android replaces Primary before it receives the reply.

<a id="更新现有安装"></a>

## Update Primary

On Primary's Maintenance page, choose **Install update package** (安装更新包) and select the release archive or its first volume. The action requires Primary's Android management authority and a ready Daemon. The APK must match the installed package and signing identity, use tekit's fixed Android version metadata and have a product version at least as high as Primary's. If tekit is running as a persistent Android process, restart the device before updating.

Daemon verifies the installed APK and requests a restart using that APK for the selected Managed Profile. [Companion setup](companion.md) owns Main User installation and registration.

<a id="部分成功与结算"></a>

## Confirm the result

Primary remembers the requested release across process replacement. It confirms completion when the running product version and installed APK match the target. If Daemon cannot start its replacement, the existing instance keeps running.

[Release archive](release.md) · [Update implementation](../implementation/installation.md#tekit-self-update) · [Daemon Activation](activation.md)
