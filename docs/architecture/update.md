# Installation update

The installation update replaces `app.tekit` in both user placements from one APK under one
operation. The Managed Primary asks for it; the daemon performs it for the main Companion and the
managed Primary. It is an installation-level update, not an update of one side or one App process.

```mermaid
flowchart LR
  package["composite update package"] --> app["Managed Primary<br/>validates candidate"]
  app -->|"one update request with APK"| daemon["daemon<br/>installation update"]
  daemon --> main["main user:<br/>install Companion"]
  daemon --> managed["managed profile:<br/>install Primary"]
  main -->|"installed APK is the source"| managed
  daemon --> restart["restart daemon from the managed installed path"]
  restart --> attach["Primary and Companion attach again"]
  app --> phase["product record<br/>update phase"]
```

> 思路：one signed installation update replaces both user installs and restarts the same managed
> target; the App owns the update record and settles it from the installed build.

## Scope and preconditions

The update changes both user installs of the one installation identity. It keeps the daemon target
and the profile unchanged. The main Companion can be missing and is installed again as part of the
update; the managed App is installed into the target profile. The managed App is not a catalogue
app and has no MDM row; tekit's main-user catalogue row and install whitelist follow the update.

A candidate is accepted only when it is the same `app.tekit` package, has the same signing
certificate as the installed build and is not a downgrade. The App accepts only the composite
release package's embedded APK; it validates the candidate before writing an update record or
calling the daemon. The daemon validates the request against the installed build before changing
either user. The installation's version identity is shared by the App install and the daemon build;
a version mismatch is reported and does not by itself start a restart.

A tekit process held as a persistent app process is refused before the update writes anything,
because the system would restart that process from the replaced APK. The operator path is a device
restart, after which the process is ordinary and the update can run.

## Progress and completion

The Primary owns the update record. It records the update as in progress before the request and
treats the installed build as the proof of completion, so a reply lost while the process is replaced
does not become a false failure. An update that stays unresolved has a bounded settle period; a
later observation of the target build turns a premature failure into completion. The daemon keeps
no update record: it installs, confirms the installed versions and schedules the daemon restart from
the managed installed path after the reply.

On success both user installs report the target build, the daemon is restarted from the managed
installed path and the Primary and Companion attach again to the same target. The main-user
catalogue row is rewritten to the version the main install reports. The update does not remove the
profile, remove the main Companion or change the VPN split.

A failure before the main install leaves the main-user App and registration recoverable; the
main-user self row is restored when the main Companion session is attached. A failure after
the main install leaves the main Companion at its installed version, because that build is already
installed; the managed side may reach the target build, in which case the daemon restarts from
that build, or may stay behind while the main side is newer. The next update converges both sides.
No rollback to the previous build is part of the operation.

The update does not write the deliberate-stop suppression; replacing the package starts a new boot
and package period. The daemon restart from the update is a direct replacement, not an automatic
activation attempt. See [activation](activation.md).

## Boundaries

Replacing `app.tekit` is this installation operation. Removing the main-user Companion and deleting
the managed profile are separate operations with their own scope and results; see
[removal](removal.md). The managed profile creation and first install are in
[profile lifecycle](profile-lifecycle.md) and [first install](../idea/first-install.md).

The install-session and signing limits are in [03-install](../primitives/03-install.md). The exact
update flow, stored update record and daemon replacement are in
[installation](../implementation/installation.md), [app](../implementation/app.md) and
[protocol](../implementation/protocol.md). The staged self-update path is in
[update](../idea/update.md).
