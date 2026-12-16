# Removal

**Intent.** Give the user two surgical destructive actions instead of one broad cleanup: remove the
main-side Companion, or delete the managed profile. Each says exactly what leaves and what stays,
and each is confirmed and reported on its own.

```mermaid
flowchart LR
  ui["Primary Maintenance"] -->|"remove main Companion"| a["main-side removal"]
  ui -->|"delete managed profile"| b["managed-profile deletion"]
  a -->|"stop, restore, remove registration"| astate["main settings and registration"]
  a -->|"after reply"| aapp["main Companion removed"]
  a --> keepA["profile, managed apps and rows stay<br/>daemon keeps serving"]
  b -->|"after reply"| bprofile["target profile removed"]
  b --> bclean["marker and activation mirror cleared"]
  b --> bexit["daemon exits after confirmation"]
  b --> keepB["main Companion and its registration stay"]
```

> 什么招数/效果（Intent）：remove only the main side or only the managed profile; keep the other
> side and keep each operation's result its own.

## Rough assembly

Both actions start from the Maintenance page, each with its own confirmation. They need a live
daemon and the Managed Primary's session. The daemon owns the internal order; the caller does not
choose internal stages. A result reports failed items of that operation only.

Main-side removal stops the main-user ensure loop, restores the main-user settings tekit changed,
removes tekit's main-user helper rows and self registration, clears the main-user auto-activation
mirror, and removes the main-user App after the reply. It keeps the managed profile, the managed
apps and their catalogue rows, and the daemon keeps serving. A failure before the reply leaves the
main-user App installed, re-asserts the registration when the Companion session is attached and
restarts the main-user ensure loop; a failure after the reply is recorded.

Managed-profile deletion replies, then asks the system to delete the target profile. When the
profile is confirmed gone, it stops the main-user ensure loop, clears the marker that names it,
clears the main-user auto-activation mirror and exits the daemon. An absent profile is idempotent:
the same main-user values are cleared without waiting for a deletion. It does not touch the main
Companion, tekit's main-user row or the install whitelist, and it does not check a profile owner.
Preflight failures are returned; a post-reply failure is recorded and the daemon stays serving.

The exact scopes and invariants are in [removal](../architecture/removal.md). The profile facts are
in [profile lifecycle](../architecture/profile-lifecycle.md).

## Staged path

| Phase | Main-side removal | Managed-profile deletion |
| --- | --- | --- |
| Ask | Confirm the main-side removal on a live daemon | Confirm profile deletion on a live daemon |
| Before reply | Stop the main ensure, restore main settings and helper rows, remove tekit's main row and whitelist | Check the target and the deletion capability |
| Reply | Return failed items; the daemon stays serving | Return preflight failures; the deletion is scheduled after the reply |
| After reply | Remove the main-user App; on failure record it and restore registration if the Companion session is attached | Delete the target profile, confirm its absence, stop the main ensure, clear the marker and activation mirror, exit the daemon |
| Idempotence | A missing main App is success | A missing target profile is success |

## Manual flow and fallback

The two actions are separate entries on the Maintenance page and are never combined. Both need a
live daemon and the Primary session; there is no daemon-free shell or system-uninstaller path in
the product. A pre-reply failure appears in the operation's failure dialog and can be retried from
the same action. A post-reply failure is recorded in the daemon's status and log; the daemon's
continued service allows the state to be inspected.

The main-side removal is not a way to delete the managed profile or the managed apps, and profile
deletion is not a way to remove the main Companion. The installation update's package replacement
is in [update](update.md); activation suppression is in [activation](activation.md).

The exact operations, result shapes and UI behavior are in
[removal](../implementation/removal.md), [ui](../implementation/ui.md) and
[protocol](../implementation/protocol.md). The platform constraints behind main-user state and
profile deletion are in [05-state](../primitives/05-state.md),
[07-hidden-api](../primitives/07-hidden-api.md) and [02-mdmservice](../primitives/02-mdmservice.md).
