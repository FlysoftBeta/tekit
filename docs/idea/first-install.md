# First install

Bootstrap installs Primary in a dedicated Managed Profile on a supported Android 9 device. The device user keeps Main User unlocked and in the foreground and authorizes the host's ADB connection.

```mermaid
flowchart LR
  boot["Run Bootstrap"] --> pick{"Work profile pointer saved?"}
  pick -->|Yes| reuse["Use the selected profile"]
  pick -->|No| create["Android creates a profile and Bootstrap saves its ID"]
  reuse --> deploy["Deploy Primary"]
  create --> deploy
  deploy --> ready["Primary Settings confirms readiness"]
  ready -.-> daemon["Attempt Daemon startup and report the result"]
```

> **Intent** Use one profile for deployment and retries, and confirm success from Primary's own Settings page.

<a id="配置链"></a>

## Get Primary ready

Choose whether to install Companion in Main User when preparing the [installer config](../../boot/README.md#installer-config). Set `installCompanion` to `false` to start with Primary alone. You can request Companion later in Network or Maintenance.

Bootstrap uses the saved work profile pointer. If there is no pointer, Bootstrap asks Android to create the work profile through its EvenWhenDisallowed profile creation path, which bypasses the Main User's managed-profile creation restriction. Android still applies its remaining user policy and permission checks. Bootstrap saves the new profile's ID before installing Primary and registering tekit as its Profile Owner.

Primary loads its settings and confirms readiness when its Settings page has focus in the unlocked profile and its Android management checks pass. The status and Network pages, work profile app management and the Dock app grid are available with Daemon offline. Open Dock through Android Files or choose Overlay and grant Android overlay permission to use the floating shortcut. Primary can also configure and run the work profile VPN under Android's local VPN policy.

<a id="中途失败"></a>

## Read the result

Retry with the same APK if deployment stops after Android registers tekit as Profile Owner but before the profile starts for the first time. Bootstrap finishes starting the selected profile and continues setup. For a profile that has already started, turn off quiet mode and unlock the profile before reinstalling. Rerun Bootstrap if Primary asks to restore a deployment grant.

If the installer says Primary could not prepare its product record, check Settings in the work profile for the read or save error. Primary preserves a malformed record so you can recover its contents.

After Primary is ready, Bootstrap attempts to start Daemon. A separate warning means the attempt failed or Primary could not confirm a ready session. You can use Primary offline and check the current connection on its status page. That page offers [manual Activation](activation.md). [Companion setup](companion.md) uses a ready Daemon connection to configure Main User.

[Work profile lifecycle](profile.md) · [Bootstrap implementation](../implementation/bootstrap-helper.md)
