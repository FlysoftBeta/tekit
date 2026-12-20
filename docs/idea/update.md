<a id="安装更新"></a>

# Installing an update

An update uses one signed APK to replace Primary and any Companion already installed in Main User. Primary requests the update from Maintenance and Daemon updates the existing installations. The build installed in the Managed Profile confirms completion.

```mermaid
flowchart LR
  pick["Choose the release archive or first volume"] --> verify["Check package identity, signer and version"]
  verify --> installed{"Is Companion installed?"}
  installed -->|Yes| companion["Update Companion in Main User"]
  installed -->|No| primary["Update Primary in the Managed Profile"]
  companion --> primary
  primary --> restart["Request a Daemon restart from the installed APK"]
  primary --> result["Confirm the update from Primary's installed build"]
```

> **Intent** Update the tekit installations already on the device and determine the result even if replacing Primary interrupts its connection to Daemon.

<a id="更新现有安装"></a>

## Update the existing installations

On Primary's Maintenance page, choose **Install update package** (安装更新包) and select the release archive or its first volume. The action requires Primary's Android management authority and a ready Daemon. The APK must match the installed package and signing identity, and its version must be at least as high as the highest installed version. If tekit is running as a persistent Android process, restart the device before updating.

When Companion is installed, Daemon updates it and its catalogue registration, then updates Primary. A device with only Primary updates Primary directly. Daemon requests a restart from the updated build in the selected Managed Profile. To add Companion, use [Companion setup](companion.md).

<a id="部分成功与结算"></a>

## Confirm the result

Primary keeps a record of the requested update. If it loses the reply during replacement, Primary checks its installed version. At the requested version, it also checks that the installed APK matches the selected update. A newer installed version satisfies the request. An installed Companion update stays in place if a later step fails. A subsequent eligible update can bring both installations to the same version. If the Daemon replacement fails, the existing instance keeps running.

[Release archive](release.md) · [Update implementation](../implementation/installation.md#tekit-self-update) · [Daemon Activation](activation.md)
