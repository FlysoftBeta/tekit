# Installation update

**Intent.** Replace the installation in every existing placement from one signed composite package
under one device-wide identity, then restart the same managed daemon from the managed installed
path. The user does not choose a side. A missing main Companion is not created by the update; only
Companion setup creates it, and the update changes neither the setup intent nor that boundary.
Completion is judged by the installed managed build, so a lost reply does not turn a completed
update into a failure.

```mermaid
flowchart LR
  pick["Maintenance: pick the package<br/>or its first volume"] -->|"following volumes when needed"| app["Managed Primary"]
  app -->|"same package and signer,<br/>not lower than the installed placements"| request["one update request<br/>with the APK"]
  request --> daemon["daemon"]
  daemon -->|"main Companion present"| main["update the main placement"]
  daemon -->|"main Companion absent"| managed["managed placement only"]
  main --> both["update the managed placement<br/>from the main installed source"]
  managed --> both
  both --> restart["restart from the<br/>managed installed source"]
  app --> record["update record"]
  record --> settle["settled from the<br/>installed managed build"]
  restart --> settle
```

> 构想 → Intent：one package and one operation replace only the placements that exist, restart the
> same managed target, and let the installed build settle completion.

## Rough assembly

The App accepts the composite release archive or its first volume and asks for the following
volumes when the stream needs them. It reads only the update APK from the package and validates
the package identity, signer and version before it records or requests the update. The daemon
validates the candidate against each installed placement before any write. A candidate for
another package or signer, or below either installed placement, is refused before any install.

The target version is at least the maximum of the installed managed and main versions when the
main Companion exists, and the installed managed version when it is absent. A retry after a
partial update therefore cannot lower the placement that already reached a higher version.

The App records the update as in progress and sends one request carrying the APK stream. The
daemon keeps no update record. It updates the managed placement always and the main placement
only when the main Companion exists:

- **Main Companion present:** write the target main-user self row from the shared installation
  build, install the main Companion from the request through the framework install primitive
  (which ensures the installation's whitelist entry), read the installed build back, rewrite the
  self row, refresh the catalogue, install the managed App from the main Companion's installed
  source through the same primitive, and schedule the daemon restart from the managed installed
  path.
- **Main Companion absent:** install the managed App from the request through the framework
  install primitive (which ensures the whitelist entry), refresh the catalogue, and schedule the
  daemon restart from the managed installed path. The update writes no main-user self row, creates
  no main Companion and enters no main recovery path.

The update removes no profile, no main Companion and no VPN split. A failure before the managed
install restores the main row only while the main session attached at the start exists; a
failure after the main install keeps the installed main build and records the managed readback.
A managed readback that proves the target schedules the restart. There is no rollback to a
lower build; the next update converges the placements.

The App settles the record from the installed managed version. An in-progress record is settled
after a bounded wait, and a later observation of the target build turns a premature failure into
completion. A persistent App process is refused before the update writes anything; the operator
path is a device restart.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Choose | Pick the archive or first volume and supply following volumes | The package is recognised and its APK is validated | A wrong package, signer, downgrade or volume order is refused before the request |
| Request | Record the update as in progress and send one request | The daemon accepts the target | A definite rejection marks failure; a request that may have executed stays in progress |
| Install | Update the main Companion when present, then the managed App from the installed main source; with no main Companion, install the managed App from the request | The existing placements report the target version | A pre-install failure restores the main row while the main session is attached; a later failure keeps the main install that succeeded |
| Restart | Replace the daemon from the managed installed source | The same managed target serves and reattaches | A failed replacement leaves the running daemon serving |
| Settle | Resolve the record from the installed managed build | The record is complete | The record stays open until its bounded wait; a later target build completes it |

## Companion setup and activation

The update leaves the App setup intent unchanged: a pending setup remains owed, a removed intent
stays removed, and a done intent stays done. When the main Companion exists it is updated even
though the App records `REMOVED`; the daemon's boundary is the actual installation. A missing main
Companion is created only by Companion setup, automatically while the intent is pending or through
the explicit setup retry. A done intent never auto-creates an externally removed main Companion;
its explicit retry repairs it.

The update does not use the Companion's automatic activation to start the daemon: the daemon
schedules its own replacement from the managed installed path. The update writes no deliberate-stop
suppression. Replacing the package begins a new boot and package attempt period, so a later daemon
absence is eligible for the Companion's one automatic attempt. The Primary's manual activation page
is the operator path when the automatic path does not apply. See [activation](activation.md).

## Failure and fallback

A definite failure leaves the existing installation usable and can be retried with a corrected
package. A failure after the main Companion replacement leaves the main side at the version it reached while
the managed side may be behind; the next update converges the installation. There is no rollback to
a lower build and no downgrade.

The managed-profile deletion and main-side removal are separate operations with their own scope;
see [removal](removal.md). The profile is created or adopted only by first install; see
[profile](profile.md) and [first install](first-install.md). The release package that carries the
update APK is in [release](release.md).

The installation and placement model is in
[installation and roles](../architecture/README.md#installation-and-roles); the update boundary
and failure limits are in
[Installation update](../architecture/README.md#installation-update); the setup intent is in
[Companion setup intent](../architecture/README.md#companion-setup-intent) and
[Companion setup](../architecture/README.md#companion-setup). The exact flow is in
[installation](../implementation/installation.md) and [app](../implementation/app.md).
