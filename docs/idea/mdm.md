# OEM catalogue and application list

**Intent.** Use the OEM `APP_INFO` catalogue as the application store without mistaking a catalogue
row for an installed package. The App chooses the management scope and reviews changes; the daemon
writes the provider and keeps tekit's own row current; the system-app store and the managed-app
list stay separate.

```mermaid
flowchart LR
  login["OEM login"] --> fetch["fetch and filter the list"]
  fetch --> payload["list plus keep set"]
  payload --> plan["daemon plan against the catalogue"]
  plan --> review["App review"]
  review -->|"selected changes"| apply["daemon apply"]
  apply --> catalog["OEM APP_INFO provider"]
  catalog --> store["system-app store"]
  catalog --> selfrow["tekit's own row"]
  managed["primary's managed apps"] --> packages["main-user packages"]
  packages -->|"separate install / uninstall"| catalog
  selfrow --> catalog
```

> 什么招数/效果（Intent）：the provider is the store; the App reviews what changes; installed
> packages and catalogue rows remain separate facts.

## Rough assembly

The provider is authoritative and the daemon keeps no local catalogue copy. The App reads the
catalogue view through the daemon. tekit's own row is derived from the attached Companion build,
asserted when the Companion attaches and at the catalogue operations that install, update or remove
tekit; the application-list plan never contains or deletes it. The row and the install whitelist
keep tekit installable through the OEM store.

tekit's managed apps are main-user packages chosen by the App. A managed install combines a
catalogue row and a package install, with the App holding the management scope, pending state and
install claim. A system app is installed from its catalogue download URL and stays outside the
managed list and hidden-app selection. The system-app store shows catalogue rows outside the
managed scope; the two App lists are disjoint. A system-app uninstall removes the package and keeps
the row; a managed uninstall removes the package and its row. tekit itself is replaced by the
installation update and removed by the removal operations, not by the generic package actions.

The application-list refresh is a catalogue sync, not an install or uninstall command. The App logs
in to the OEM API, fetches and filters the list for the device model and login grant type, then
sends the normalized entries with a keep set. The daemon computes insert, update and delete
candidates against the catalogue at call time. The App reviews the plan; the daemon recomputes it
and applies only the selected changes, then asserts tekit's own row and refreshes the catalogue. The
keep set is the managed apps, the MDM scope and unresolved claims, so those packages are not
proposed for deletion. See [MDM](../architecture/mdm.md) for the authority and failure boundaries.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Read | Log in and fetch the OEM list; filter by device model and grant | Decoded entries and dropped-entry counts | No login or a failed fetch leaves the catalogue and scope unchanged |
| Plan | Send the list and keep set; daemon computes changes | Insert, update and delete candidates against the provider | Malformed entries cannot become rows and are dropped; absent packages become delete candidates |
| Review | App shows the candidates and the blocklist | A selected set of `(package, change)` keys | The App's earlier plan is not trusted; the daemon recomputes |
| Apply | Daemon writes the selected rows and refreshes the catalogue | Rows inserted, updated or deleted as selected; self row asserted | A batch is not a transaction; a partial apply is visible and repeatable |
| Store | Read the catalogue for the system-app store and install or uninstall separately | Installed and catalogue facts stay separate | A package operation never creates or deletes a row for the system-app store |

## Manual flow and fallback

The user refreshes the application list, reviews the proposed changes and selects what to apply.
A partial apply leaves the successful rows in place; the same sync can be reviewed again. A failed
fetch or login changes nothing. Installing a system app from its store row and uninstalling it are
package actions; the row remains. A managed app's uninstall clears the package, row and management
state only after the package and row operations succeed.

The OEM MDM interface, signed request shape, fixed response bodies and OEM API assets are in
[08-rules](../primitives/08-rules.md); the provider and API constraints are in
[02-mdmservice](../primitives/02-mdmservice.md) and [04-api-server](../primitives/04-api-server.md).
The exact interactions are in [mdm](../implementation/mdm.md) and
[protocol](../implementation/protocol.md). The installation and session constraints are in
[03-install](../primitives/03-install.md).
