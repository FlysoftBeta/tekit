# Managed profile lifecycle

The managed profile is the target user of the daemon and the home of the Managed Primary. Its
existence is a system fact with a marker in the main user's `Settings.Global`. Provisioning creates
or adopts it; normal operation reads it; removal deletes it. No other path changes its existence.

```mermaid
flowchart LR
  absent["no marker, no managed child"] -->|"first install: create"| created["profile created"]
  marked["marker names sole managed child"] -->|"first install: adopt"| ready["profile ready<br/>running, unlocked, initialized"]
  created --> ready
  ready --> running["Managed Primary<br/>daemon target"]
  running -->|"managedProfile.delete"| gone["profile deleted<br/>marker cleared"]
  gone -.->|"only a new first install creates again"| absent
  ready -->|"daemon restart on update/restart"| running
```

> 思路：provisioning creates or adopts one marked managed profile; the daemon validates and serves
> it as a fixed target; only an explicit managed-profile deletion removes it.

## Creation and adoption

A profile is created or adopted only by the first-install provisioning helper. It runs before the
managed App is installed and works from the installed main-user APK.

The helper decides from the marker and the main user's managed children:

- **Create.** With no marker and no managed child, it creates one managed profile whose parent is
  the main user and records the marker with that user's id. The created profile is waited on until
  it is running, unlocked and initialized; a failure leaves the profile and marker in place.
- **Adopt.** With a valid marker, the marker must parse to a user id and name the sole managed child
  of the main user. That profile is adopted only when it is enabled and not quiet; adoption also
  waits for it to be ready.
- **Conflict.** An existing managed child without a marker is not adopted, because the missing
  marker cannot prove ownership. A malformed marker, no managed child, several managed children, a
  marker that names another child, or a disabled or quiet profile is a conflict. The helper reports
  the conflict and changes nothing.

The helper never sets or queries a profile owner, never enables or un-quiets a profile, and never
replaces an existing marker. The product sets no profile owner; profile owner is not a role in
tekit's model.

Provisioning writes the marker before the managed App is installed. The managed App is then
installed into that user by the bootstrap; the main-user Companion is installed separately. A
profile is not adopted from a main-user installation, and no App data is imported. See
[first install](../idea/first-install.md).

## Ready and running

A ready profile is running, unlocked and initialized. A profile that is not running is started in
the background during provisioning; it is not brought into the foreground. A profile that is
running and unlocked but whose initialized flag cannot be read counts as ready.

Provisioning and the ready wait are bounded. A profile that does not become ready is reported as a
failure; the marker and the profile stay for diagnosis and a later provisioning run. The helper
does not roll back a created profile.

## Normal operation

Normal operation treats the profile as system state:

- the daemon starts only when the target is a managed profile of the main user, checked against the
  system's profile list;
- the Primary's process resolves its runtime role from its own user and the public profile list;
- reads of profile facts come from the system profile, package and policy services;
- no normal daemon or App operation creates, enables, re-quiets, adopts or repairs a profile.

A daemon restart, an installation update and a fresh App attach do not create a profile. A profile
that exists stays the target of the running daemon until an explicit removal deletes it.

The marker in `Settings.Global` names the managed profile for the operations that must find it
without a context from that profile, such as the Companion's automatic activation. A missing or
invalid marker yields no target; it never falls back to the main user. Profile deletion clears the
marker when it names the deleted profile. See [activation](activation.md).

## Deletion

Deletion is a separate explicit operation owned by [removal](removal.md). It removes the target
profile and the marker that names it. A profile that has been deleted is created again only by a
new first-install provisioning run; normal startup does not recreate it.

## Platform references

Profile creation, readiness and deletion use the user and profile capabilities described in
[07-hidden-api](../primitives/07-hidden-api.md), the install and session constraints in
[03-install](../primitives/03-install.md), and the uid and SELinux boundary in
[12-acl](../primitives/12-acl.md). The exact helper and removal contracts are in
[bootstrap-helper](../implementation/bootstrap-helper.md),
[installation](../implementation/installation.md) and [removal](../implementation/removal.md).
