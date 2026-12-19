# Removal

**Intent.** Give the user two independent destructive actions, not one broad cleanup: remove the
main side, or delete the managed profile. Each states what leaves and what stays, has its own
confirmation and reports its own failures. There is no combined removal action and no automatic
cascade between the two actions.

```mermaid
flowchart LR
  ui["Primary Maintenance"] -->|"remove the main side"| a["main-side removal"]
  ui -->|"delete the managed profile"| b["managed-profile deletion"]
  a -->|"before the call:<br/>App records the setup intent REMOVED"| intent["setup intent"]
  a -->|"stop ensure, restore main settings,<br/>remove helper rows, self row, whitelist and mirror"| astate["main-user state"]
  a -->|"after reply"| aapp["main Companion removed"]
  a --> keepA["managed profile, managed apps,<br/>catalogue rows and daemon stay"]
  b -->|"after reply"| bprofile["target profile removed"]
  b --> bclean["marker and activation mirror cleared"]
  b --> bexit["daemon exits after confirmation"]
  b --> keepB["main Companion, its row and whitelist stay;<br/>the forwarder has no daemon and is inert"]
```

> 构想 → Intent：remove only the main side or only the managed profile, keep the other side, and
> keep each operation's result its own.

## Rough assembly

Both actions start from the Maintenance page, each with its own confirmation. They need a live
daemon and the Managed Primary's session. When no daemon is connected neither action starts, and
the Maintenance page points to the platform settings uninstall for the main Companion. The daemon
owns the internal order; the caller expresses the action and receives the failed items of that
action only.

**Main-side removal** removes the main Companion, the main-user settings tekit set, tekit's
main-user helper-policy rows, its main-user MDM row, the installation's install whitelist entry
and the auto-activation mirror. The managed profile, the managed apps, their catalogue rows and
the daemon stay.

Before the daemon call the App records the setup intent `REMOVED`; if the intent cannot be stored
the call is not started. The intent stays `REMOVED` for every outcome, including a failed or
uncertain call, so the product does not create the main side again automatically. The main side
is set up again only by an explicit setup retry or a fresh installation. The Maintenance page
offers the setup retry for every recorded intent: it retries a pending setup, restores a removed
one, and repairs a done main placement removed outside the product. A failed removal can be
retried as the same removal action.

The daemon stops the main ensure, restores the main-user settings tekit set, removes the
helper-policy rows, removes the installation's whitelist entry and the main self row with the
catalogue refresh when the OEM mdmservice is present, and removes the main App after the reply. A
failure before the reply leaves the main App installed, re-asserts the self row and install-whitelist
entry while the main session is attached, restarts the main ensure and returns the failed items. A
failure after the reply is recorded; a failed App removal restores the self row and install-whitelist
entry while the main session remains.
An absent main App is success. The action writes no boot suppression and no activation attempt.

**Managed-profile deletion** removes the daemon's target profile and the main-user values that
name it. The daemon replies, the system deletes the target profile, the daemon confirms the
absence within a bounded window, clears the marker only when it names the target, clears the
auto-activation mirror and exits. The Managed Primary and its product record go with the profile.
An absent target is idempotent: the applicable main-user values are cleared and the daemon exits.
A preflight failure is returned while the daemon keeps serving; a post-reply failure is recorded
while the daemon keeps serving.

The main Companion, its MDM row and the installation's whitelist entry stay after the profile
deletion. The forwarder establishes or keeps no TUN without a connected daemon, so the retained
Companion is inert and leaves no full-route TUN. The operation touches no main Companion state, no
self row, no whitelist and no catalogue refresh.

## Order boundary

The two actions do not cascade. If the user wants both the main Companion and the managed profile
removed, main-side removal must run before the profile deletion. After the profile deletion the
Managed Primary and its Maintenance action are gone, so the platform uninstall is the remaining
path for the main Companion. The profile is then created again only by a new first install.

No action checks or sets a profile owner. There is no combined removal action, no caller-selected
stage list and no automatic cleanup of the other side.

## Staged path

| Phase | Main-side removal | Managed-profile deletion |
| --- | --- | --- |
| Ask | Confirm on a live daemon | Confirm on a live daemon |
| Intent and preflight | Record `REMOVED`, then let the daemon stop the main ensure | Check the target and the deletion capability |
| Before reply | Restore main-user settings, remove helper rows, the whitelist entry, the self row and the mirror | Return preflight failures; schedule the deletion after the reply |
| Reply | Return failed items; the daemon stays serving | The deletion is scheduled after the reply |
| After reply | Remove the main App; on failure record it and restore the registration while the main session is attached | Delete the target profile, confirm its absence, clear the marker and mirror, and exit the daemon |
| Idempotence | A missing main App is success | A missing target profile is success |

## Failure and fallback

The two actions are separate entries on the Maintenance page and are never combined. Both need a
live daemon and the Primary session; there is no daemon-free removal path inside the product.
When no daemon is connected, the Maintenance page points to the platform settings uninstall for the
main Companion. A pre-reply failure appears in that action's failure dialog and can be retried from
the same action. A post-reply failure is recorded in the daemon's status and log; the daemon's
continued service allows the state to be inspected.

Main-side removal is not a way to delete the managed profile or the managed apps, and profile
deletion is not a way to remove the main Companion. The installation update is in [update](update.md);
activation suppression is in [activation](activation.md); the profile intent is in
[profile](profile.md).

The two scopes and invariants are in [Main-side removal](../architecture/README.md#main-side-removal)
and [Managed-profile deletion](../architecture/README.md#managed-profile-deletion); the setup
intent is in [Companion setup intent](../architecture/README.md#companion-setup-intent) and the
forwarder boundary is in [VPN](../architecture/README.md#vpn). The exact operations, result shapes
and UI behavior are in [removal](../implementation/removal.md), [ui](../implementation/ui.md) and
[protocol](../implementation/protocol.md).
