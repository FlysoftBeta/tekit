<a id="oem-应用目录"></a>

# App management and the OEM catalogue

Primary manages apps in its Managed Profile and tracks Main User apps that the user manages through tekit. The OEM catalogue supplies package records for Main User. Registration updates a catalogue record. Android reports whether the package is installed and which version is present.

```mermaid
flowchart LR
  source["Read the OEM app list"] --> review["Review and select catalogue changes in Primary"]
  review --> apply["Daemon applies selected changes"]
  apply --> catalogue["Main User OEM catalogue"]
  file["Choose a Main User package file"] --> register["Register package metadata"]
  register --> catalogue
  file --> install["Install the package in Main User"]
  catalogue -->|"Matching package and version"| install
  install --> result["Read the installed version from Android"]
```

> **Intent** Let users approve catalogue changes and verify registration and installation separately.

<a id="应用清单与安装"></a>

## Manage apps and review catalogue changes

- **My Apps** (我的应用) shows user apps installed in the Managed Profile and reads their installation status from Android.
- **Outside Apps** (域外应用) shows Main User packages that Primary tracks and reports catalogue registration and installation status separately. The user can register, install, delete a registration or uninstall a package. Installing requires a catalogue record for the same package and version. Deleting a registration may also cause the OEM management service to remove the package.
- **System Apps** (系统应用) shows catalogue entries outside the scope of Outside Apps. Removing a package through this list keeps its catalogue entry available for future installation.

Primary gets the app list for the signed-in OEM account and device model. It presents proposed additions, updates and removals from Daemon for review. Daemon preserves catalogue entries for packages tracked by Primary when planning removals and checks the selected changes against the current catalogue before applying them. If some writes fail, successful changes stay in place and the user can review the remaining changes on the next sync.

<a id="tekit-自身的目录记录"></a>

## tekit's catalogue registration

Companion setup and removal handle tekit's Main User registration. Applying a reviewed app list also writes the registration when Companion is installed. The list of changes shown for review excludes the tekit entry.

[MDM catalogue implementation](../implementation/mdm.md) · [Package operations](../implementation/installation.md) · [Companion setup](companion.md) · [Installing an update](update.md) · [Removal](removal.md)
