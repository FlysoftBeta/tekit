# Removal

Two destructive intents have different scopes and different results. Main-side removal removes the
main user's Companion and tekit's main-user registration; managed-profile deletion removes the
daemon's target profile and everything in it. They are separate operations, separately named,
separately confirmed and separately reported. Neither is a combined cleanup of the product.

```mermaid
flowchart LR
  primary["Managed Primary<br/>Maintenance"] -->|"companion.remove"| mainside["main-side removal"]
  primary -->|"managedProfile.delete"| profile["managed-profile deletion"]
  mainside -->|"after reply"| mainapp["main-user App removed"]
  mainside --> keep1["managed profile, managed apps<br/>and catalogue rows stay"]
  mainside --> serving["daemon keeps serving"]
  profile -->|"after reply"| target["target profile deleted"]
  target --> cleanup["marker and auto-activation<br/>mirror cleared"]
  target --> exit["daemon exits after confirmation"]
  profile --> keep2["main Companion, its row<br/>and whitelist stay"]
```

> 思路：one operation removes only the main side; the other deletes only the target profile; the
> daemon stays serving for the first and exits for the second.

## Shared boundaries

Both operations are requested by the Managed Primary on a live daemon session. The daemon target is
the managed profile; the main user is never a target and has no removal operation of its own. The
operations act on the side their names describe, not on both sides.

Both operations are daemon-backed. The Maintenance page offers the two actions separately; each has
its own confirmation, its own result and its own failure surface. The daemon owns the operation's
internal ordering and cleanup; the App supplies no plan and selects no internal stage. A result
carries the failures of that operation, and the internal stages stay internal. The exact UI and
protocol are in [ui](../implementation/ui.md) and [protocol](../implementation/protocol.md).

Both operations run with a live primary session and the daemon's fixed scope ownership. A removal that cannot be completed before its reply reports failures and does not
remove the target App; a failure after the reply is recorded while the daemon continues its
service. Each operation is idempotent with respect to an already absent target.

## Main-side removal

Main-side removal removes the main user's Companion App and the main-user state tekit owns:

- the main-user settings tekit changed back to their neutral state, including the accessibility
  entry, assistant, VPN settings, VPN icon, DocumentsUI state and density trial;
- tekit's helper-policy rows and the main-user auto-activation mirror;
- tekit's own main-user MDM row and its install-whitelist entry, with the catalogue refresh that
  follows a catalogue change;
- the main-user App itself, removed after the reply so the result reaches the caller first.

It stops the main-user ensure engine before restoring the settings and keeps the daemon serving
after the attempt, because the daemon's target is the managed profile. It does not delete the
managed profile, the managed apps or their catalogue rows. The profile, its App and the managed-app
list stay; the main user has no Companion for the forwarder and activation until a first install or
an installation update installs it again.

A failure before the reply leaves the main-user App installed, re-asserts tekit's main-user
registration when the Companion session is attached, restarts the main-user ensure engine and
returns the failed items. A failure after the reply is logged and recorded; a failed App removal
also restores the registration while the Companion session is attached. The daemon keeps
serving either way.

## Managed-profile deletion

Managed-profile deletion removes the daemon's target profile and with it the Managed Primary, its
settings and data. The main-user Companion, tekit's main-user MDM row and the install whitelist stay.

The daemon replies first, then asks the system to delete the target. It stops the main-user ensure
engine before clearing main-user values so the last policy cannot write the mirror again. It
confirms the profile's absence over a bounded window and only then clears the marker when the marker
names the deleted profile, clears the main-user auto-activation mirror and exits. If the profile is
already absent, the operation is idempotent: it clears the applicable main-user values and exits the
daemon. If the profile is present after the confirmation window, the failure is recorded and
the daemon stays serving.

Deletion does not check a profile owner, and it removes the profile even when an owner is present;
the product sets no owner. Its preflight failures, such as an unreadable profile list or an
unavailable system deletion method, are returned in the result. It does not touch the main Companion,
tekit's main-user MDM row or the install whitelist.

The profile lifecycle behind this operation is in [profile lifecycle](profile-lifecycle.md). The
staged removal path is in [removal](../idea/removal.md), and the exact operation contracts are in
[removal](../implementation/removal.md).
