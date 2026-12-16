# Installation update

**Intent.** Replace the whole installation, both user installs included, from one signed
composite package, then restart the same managed daemon. The user should not choose which side to
update, and a lost reply must not turn a completed update into a failure.

```mermaid
flowchart LR
  pick["Maintenance: pick package<br/>or first volume"] -->|"more volumes if needed"| app["Managed Primary"]
  app -->|"same package, signer, not lower"| request["one update request<br/>with the APK"]
  request --> daemon["daemon<br/>main Companion and managed App"]
  daemon --> restart["restart from the managed<br/>installed path"]
  restart --> attach["both sessions attach"]
  app --> state["update record<br/>in progress"]
  attach --> settle["settled from the<br/>installed build"]
  state --> settle
```

> 什么招数/效果（Intent）：one package, one operation, both user installs, one managed-target
> restart, and completion judged by the installed build.

## Rough assembly

The App accepts the composite release archive or its first volume and asks for the following
volumes when the stream needs them. It reads only the update APK from the package and validates the
package name, signing certificate and version before it records or requests the update. A candidate
for another package, another signer or a lower version is refused before any install.

The App records the update as in progress and sends one request carrying the APK bytes and the
target metadata. The daemon installs the main Companion from the request stream and the managed
Primary from the main Companion's installed APK, writes the main-user self row and install
whitelist for the target version, and schedules the daemon restart from the managed installed path
after the reply. The main Companion can be absent and is installed again by the update. The managed
Primary has no MDM row.

The App owns the update record. The daemon keeps no update state. Completion is observed from the
managed installed version, not only from the reply; an in-progress record is settled from the
installed build after a bounded wait, and a later observed target build turns a premature failure
into completion. See [update](../architecture/update.md) for the ownership and
[installation](../implementation/installation.md) for the exact flow.

A process held in the persistent-app list is refused before the update writes anything; the
operator path is a device restart so the process becomes ordinary.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Choose | Pick the archive or first volume; supply following volumes | The package is recognized and its APK is validated | A wrong package, signer, downgrade or volume order is refused before the request |
| Request | Record the update as in progress and send one request | The daemon accepts the target | A definite rejection marks failure; a request that may have executed stays in progress |
| Install | Replace the main Companion, then the managed Primary from the installed main APK | Both user installs report the target version | A pre-install failure restores the main row when the Companion session is attached; a later failure keeps the main install that succeeded |
| Restart | Replace the daemon from the managed installed path | The same managed target serves and reattaches | A failed replacement leaves the running daemon serving |
| Settle | Resolve the record from the installed build | Completed record | The record stays open until its bounded wait; a later target build completes it |

## Companion activation and the manual path

The update replaces the Companion together with the Primary. It does not use the Companion's
automatic activation to start the new daemon: the daemon schedules its own replacement from the
installed path. The installation update does not write the deliberate-stop suppression. Replacing
the package starts a new boot and package attempt period, so after the update a later daemon
absence is eligible for the Companion's one automatic attempt. The Primary's manual activation page
remains the operator path when the automatic path does not apply. See [activation](activation.md).

## Manual flow and fallback

The user starts the update from the Maintenance page by choosing the package file; the App asks for
the remaining volumes when the stream crosses them. A definite failure leaves the previous install
usable and can be retried with a corrected package. A failure after the main Companion was replaced
leaves the main side at the version it reached while the managed side may be behind; the next
update converges the installation. There is no rollback to the previous build and no downgrade.

The managed-profile deletion and main-side removal are separate operations with their own scope;
see [removal](removal.md). The profile is created or adopted only by first install; see
[profile](profile.md) and [first install](first-install.md). The device-side release package is
handled in [release](release.md), with the exact commands in
[implementation/release.md](../implementation/release.md).
