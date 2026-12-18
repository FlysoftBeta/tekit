# OEM catalogue and application list

**Intent.** Use the OEM application catalogue as the application store while keeping a catalogue
row and an installed package as separate facts. The App chooses the management scope and reviews
catalogue changes; the daemon reads and writes the provider and keeps tekit's main-user row
current from the shared installation build. The install whitelist belongs to the install
primitive, the catalogue refresh is a separate MDM-service step, and tekit's self-row display
policy is separate from the generic catalogue CRUD. The system-app store and the managed-app list
stay separate.

```mermaid
flowchart LR
  login["OEM login"] --> fetch["fetch and filter the list"]
  fetch --> payload["list plus keep set"]
  payload --> plan["daemon plan against the catalogue"]
  plan --> review["App review"]
  review -->|"selected changes"| apply["daemon apply"]
  apply --> catalog["OEM application catalogue"]
  apply --> refresh["catalogue refresh"]
  catalog --> store["system-app store"]
  install["managed-app and system-app package install"] -->|"install primitive:<br/>whitelist + package"| packages["main-user packages"]
  packages --> catalog
  build["shared installation build"] --> selfrow["tekit's main-user self row<br/>only while the main Companion is installed"]
  selfrow --> catalog
```

> 构想 → Intent：the provider is the store; the App reviews the proposed changes; installed
> packages and catalogue rows stay separate facts, and tekit's own row is a daemon-written
> installation fact.

## Rough assembly

The OEM provider is authoritative; the daemon keeps no local catalogue copy. The App reads the
catalogue view through the daemon. A catalogue row write or delete is one operation and a package
install or uninstall is another; neither owns the other.

The daemon writes tekit's own row in the main user. The row's facts are the shared installation
build: the same version, size, MD5 and signature the device-wide code carries, with no per-user
version. The row borrows its display name and type from another catalogue row and keeps its own
icon empty; that display policy belongs to the self-row composition, not to the generic provider
CRUD. The daemon writes the row only while the main Companion is installed or Companion setup is
installing it. Without the main Companion, the application-list apply leaves the catalogue without
a self row, and the setup path is the only place that writes the row before the main install. The
application-list plan never contains or proposes tekit's own row. A stale self row is removed by
the explicit main-side removal, not by an application-list apply. There is no stored
self-registration flag: the provider row and the main package read are the facts.

The install whitelist is a property of the installation, not of the self row. The install
primitive ensures the installation's whitelist entry for every install or update, including a
managed-only update when the main Companion is absent. The first install ensures it through the
bootstrap shell install. Main-side removal removes it as the main-side destruction, and a generic
uninstall removes the package's whitelist entry before uninstalling. A later install or update
re-ensures it through the install primitive. A catalogue row write or delete never owns the
whitelist.

The catalogue refresh is an MDM-service operation, separate from the install primitive and the
row write. The compositions that affect MDM-visible state call it explicitly: a row write or
delete, the self-row write, the application-list apply, the managed install and update
compositions, Companion setup and main-side removal. The framework install and the bootstrap shell
install do not refresh. The refresh has no completion signal; the next provider read decides.

tekit's managed apps are main-user packages chosen by the App. A managed install writes a
catalogue row and installs the package as separate writes; the install does not own the row. A
system app is installed from its catalogue row's download and stays outside the managed list and
hidden-app selection. The system-app store shows catalogue rows outside the managed scope, so the
two App lists are disjoint. A system-app uninstall removes the package and keeps the row; a
managed-app uninstall removes the package and then its row. tekit itself is replaced by the
installation update and removed by the removal operations, not by the generic package actions.

The application-list sync is a catalogue sync, not an install or uninstall command. The App logs
in to the OEM API, fetches and decodes the list for the device model and login grant type, and
sends the normalised entries with a keep set. The daemon computes insert, update and delete
candidates against the provider at call time. The App reviews the plan; the daemon recomputes it
and applies only the selected changes, then refreshes the catalogue. The keep set is the managed
apps, the MDM scope and the unresolved install claims, so those packages are not proposed for
deletion. A batch is not a transaction: a partial apply is visible and can be reviewed again. A
failed fetch or login changes nothing.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Read | Log in and fetch the OEM list; filter by device model and grant | Decoded entries and dropped-entry counts | No login or a failed fetch leaves the catalogue and scope unchanged |
| Plan | Send the list and keep set; the daemon computes changes against the provider | Insert, update and delete candidates | Malformed entries cannot become rows and are dropped; absent packages become delete candidates |
| Review | The App shows the candidates and the blocklist | A selected set of package changes | The App's earlier plan is not trusted; the daemon recomputes it |
| Apply | The daemon writes the selected rows and refreshes the catalogue | Rows inserted, updated or deleted as selected | A batch is not a transaction; a partial apply is visible and repeatable |
| Store | Read the catalogue for the system-app store; install or uninstall separately | Installed and catalogue facts stay separate | A package operation never creates or deletes a row for the system-app store |
| Self row | Write tekit's main-user row from the shared installation build while the main Companion is installed or setup is installing it | The row describes the installed main-user build | No main Companion means no self row; explicit main-side removal owns stale-row deletion |
| Whitelist | The install primitive ensures the entry; uninstall and main-side removal remove it | The installation is whitelisted while an install or update needs it | A row operation does not own the whitelist; a later install or update re-ensures it |

## Failure and fallback

The user refreshes the application list, reviews the proposed changes and selects what to apply.
A partial apply leaves the successful rows in place; the same sync can be reviewed again. A failed
fetch or login changes nothing. Installing a system app from its store row and uninstalling it are
package actions; the row remains. A managed app's uninstall clears the package, row and management
state only after the package and row operations succeed.

The provider authority and failure boundaries are in
[OEM catalogue and application list](../architecture/README.md#oem-catalogue-and-application-list);
the self-row, whitelist and refresh ownership is in
[Own row, install whitelist and catalogue refresh](../architecture/README.md#own-row-install-whitelist-and-catalogue-refresh);
the install and update boundaries are in
[Companion setup](../architecture/README.md#companion-setup),
[Installation update](../architecture/README.md#installation-update) and
[Main-side removal](../architecture/README.md#main-side-removal). The exact interactions are in
[mdm](../implementation/mdm.md), [protocol](../implementation/protocol.md) and
[installation](../implementation/installation.md). The catalogue intent meets the installation
paths in [update](update.md) and [removal](removal.md).
