# Managed Profile

The Managed Profile gives Primary, its apps and its Product State a dedicated Android user space. The work profile pointer identifies the one profile tekit uses.

```mermaid
flowchart LR
  bootstrap["Bootstrap records the work profile"] --> profile["Selected Managed Profile"]
  profile --> primary["Primary settings, apps and VPN"]
  profile --> daemon["Daemon serves the selected profile"]
  profile --> delete["User confirms deletion in Maintenance"]
  delete --> gone["Android deletes the profile and its data"]
```

> **Intent** Keep Primary's data and operations tied to the same work profile from setup through deletion.

<a id="资料的生命周期"></a>

## Use the selected work profile

Primary Settings, app installation and Dock require the selected Managed Profile, tekit as its Profile Owner, the active tekit admin and access to local VPN policy. If the profile selection or authority check fails, Primary opens a read-only page with reinstall guidance. Daemon and the direct Companion connection also use the work profile pointer to identify Primary. Companion's Main User authority is checked separately.

## Delete the work profile

In Primary's Maintenance page, confirm **Delete work profile** (删除工作资料) to ask Android to remove the profile, Primary and its data. Once Android confirms deletion, Daemon clears the matching work profile pointer and automatic Activation mirror, then exits. An installed Companion remains in Main User. To perform both operations from Maintenance, remove Companion first.

[First install](first-install.md) · [Removal](removal.md) · [Runtime roles and access](../architecture/README.md#installation-and-roles)
