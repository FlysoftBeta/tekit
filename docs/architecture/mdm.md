# OEM catalogue and application list

The OEM mdmservice `APP_INFO` provider is the catalogue authority: it is the store that lists the
OEM applications and their metadata. tekit reads and writes that provider but keeps no catalogue of
its own. The App owns which apps tekit manages and reviews catalogue changes; the daemon owns the
provider access and the self registration.

```mermaid
flowchart LR
  cloud["OEM application list"] -->|"App login and filter"| app["Managed Primary<br/>product scope and review"]
  app -->|"plan / selected changes"| daemon["daemon<br/>catalogue access"]
  daemon -->|"rows, refresh"| catalog["OEM APP_INFO provider"]
  catalog -->|"store view"| store["system-app store"]
  app -->|"managed apps"| managed["main-user managed packages"]
  daemon -->|"self row"| catalog
  managed -->|"separate package operations"| daemon
```

> 思路：the OEM provider is the store; the App decides scope and reviews; the daemon writes the
> provider and keeps tekit's own row current.

## Catalogue authority

The provider is the authority for the catalogue. The daemon reads it, writes single rows and asks
for the OEM catalogue refresh after a write; it never keeps a local copy that could disagree with the
provider. Rows are the store, not installation records: a row can exist for a package that is not
installed, and a package can be installed without being a tekit-managed app.

The catalogue view is consumed through the daemon and shown by the Primary. The catalogue is not
part of the product record; the App's product record holds the scope and the pending work, not a
second copy of the store.

## tekit's own row

tekit's own main-user row is derived from the attached Companion build metadata: its package,
version, signature, size, md5 and download identity. The row is asserted when the main Companion
attaches and at the catalogue operations that install, update or remove tekit. It borrows a display
identity from another catalogue entry and keeps its own icon empty. The install whitelist keeps
tekit installable through the OEM store.

The self row is outside the application-list plan: the sync never proposes, updates or deletes it,
and the write path asserts it again. A removal of the main Companion removes tekit's own row and
whitelist; a managed-profile deletion leaves them.

## Managed apps and the system-app store

tekit's managed apps are packages installed in the main user that the App lists as managed. The
"my apps" surface shows the managed list. The system-app store shows catalogue rows that are not in
the managed scope; the two lists are disjoint. A managed app is installed from a selected file
through the OEM row and package-install path, and the App owns its install claim and pending state.
A system app is installed by downloading the provider's download URL and installing it; it stays
outside tekit's managed lists and hidden-app selection. Uninstalling a system app removes the
package and keeps its catalogue row. Uninstalling a managed app removes the package and its row
only after both succeed. tekit itself is handled by the installation update and the removal
operations, not by the generic package install and uninstall paths.

The platform format and install constraints are in [02-mdmservice](../primitives/02-mdmservice.md)
and [03-install](../primitives/03-install.md).

## Application-list sync

The OEM application list is a catalogue sync, not a direct install or uninstall command. The App
reads the OEM login, fetches and decodes the list for the device model and login grant type, and
sends the normalized entries with its keep set. The daemon computes the plan against the catalogue
at call time. Missing rows are insert candidates, rows whose name or version differs are update
candidates, and current rows absent from the uploaded list and outside the keep set are delete
candidates, including OEM rows. The App reviews the plan and selects the changes; the daemon
recomputes and applies only the selected changes, then asserts tekit's own row and refreshes the
catalogue.

The keep set is the managed apps, the MDM scope and the unresolved install claims. It protects the
packages tekit installed or is installing from being proposed for deletion even when the OEM list
omits them. The OEM list is the source of what the store should contain; the review
decides which changes reach the provider.

Writes are per package and a batch is not a transaction: a partially applied review is visible as
the rows that succeeded and can be reviewed and applied again. A failed fetch or login leaves the
catalogue and product scope unchanged. Decoding drops entries that cannot become rows and keeps the
remaining list; the dropped entries are absent from the upload, so an existing row for a dropped
package is a delete candidate like any other absent package.

The OEM MDM interface, signed request shape and fixed response assets are in
[08-rules](../primitives/08-rules.md); the provider behavior and the OEM API are in
[02-mdmservice](../primitives/02-mdmservice.md) and [04-api-server](../primitives/04-api-server.md).

The exact catalogue, self-registration, app-list and install interactions are in
[mdm](../implementation/mdm.md) and [protocol](../implementation/protocol.md). The staged MDM path
is in [mdm](../idea/mdm.md).
