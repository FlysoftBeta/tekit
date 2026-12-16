# Daemon activation

Activation is how the Managed Primary reaches a running daemon for its managed profile. The
product supports a start from first-install provisioning, a manual start from the Primary, an
automatic start from the Companion, and a daemon-owned replacement during an installation update or
restart. These paths all start the same daemon for a managed target; none of them starts a daemon
for the main user.

```mermaid
flowchart LR
  config["Primary automatic-activation intent"] -->|"device policy"| ensure["daemon main ensure"]
  ensure -->|"mirror"| mirror["main-user auto-activation setting"]
  mirror --> companion["Companion automatic activation"]
  marker["managed profile marker"] --> companion
  conditions["accessibility, unlock, no daemon,<br/>no attempt, boot not suppressed"] --> companion
  companion -->|"engineering-mode page"| start["start daemon for the managed target"]
  primary["Primary manual command"] --> start
  bootstrap["first-install bootstrap"] --> start
  update["installation update / daemon restart"] --> start
  start --> primarySession["primary session published"]
  primarySession --> companionSession["companion session published"]
```

> 思路：the Primary owns the automatic-activation intent; the daemon mirrors it to the main user;
> the Companion may start the marked managed target; the daemon's own attach is the success signal.

## Enablement source

The automatic activation setting belongs to the Managed Primary's product configuration. The
Primary sends it in the device policy to the daemon's fixed main scope; the daemon's main ensure
writes the main-user setting that the Companion reads. The Companion holds no product file and does
not read a local automatic-activation value. A missing or unrecognised main-user value leaves
automatic activation enabled, matching the product default.

This is the only automatic-activation configuration source. The Companion's automatic path and the
mirror are owned as described in [ownership](ownership.md); the daemon writes the main-user value as
part of its main-scope ensure, not as a separate Companion setting.

## Start paths

| Path | Initiator | Target source | Success signal |
| --- | --- | --- | --- |
| First-install provisioning | Host bootstrap | The profile the profile helper created or adopted | The daemon serves the managed target and both user installs are verified |
| Manual activation | A person on the Managed Primary's Status page | The Primary's own managed user | The daemon attaches; the page shows the session |
| Automatic activation | The main-user Companion | The managed-profile marker | The daemon's companion session attaches after its primary session |
| Update or restart | The daemon starting its own replacement from the installed APK | The daemon's current managed target | The replacement takes over and serves the same target |

The manual page shows the direct command and opens the vendor engineering-mode page; it does not
run accessibility automation. The user runs the command there. The vendor page is a launcher, not a
result channel: success is observed from the daemon attaching, not from the page.

The automatic path requires the Companion runtime role, a connected accessibility service, an
unlocked screen, no attached or running daemon, a valid profile marker, no attempt mark for the
current period, and no boot suppression. It builds the command from the Companion's installed APK
and the marker's user. A missing, malformed or unreadable marker leaves no target; automatic
activation does not fall back to the main user.

The profile marker and the target model are in [profile lifecycle](profile-lifecycle.md) and
[processes](processes.md). The first-install path is in [first install](../idea/first-install.md).

## Attempts and suppression

An automatic activation attempt and a deliberate daemon stop are the two events that can prevent a
later automatic start:

- Starting the automation records an attempt mark for the current period. A period ends with a
  system boot or a package replacement, so an installation update starts a new period. A failed or
  stopped daemon is not retried automatically within the same period.
- A deliberate stop writes the current boot count into the main-user suppression marker before the
  daemon stops. The Companion treats the current boot as suppressed while the marker names it. A
  missing or malformed marker, a different boot, or a failed read does not suppress; a failed
  suppression write does not block the stop.

A restart, an installation update and either removal operation do not write the stop suppression.
The primary session attaches first and the companion session is established after it. A daemon replacement
during an update or a restart is therefore complete without an automatic activation attempt.

## Boundaries

The Companion automatic path is optional. Without a connected accessibility service, or without a
valid target, it does nothing and the Primary's manual page remains the operator path. The manual
path does not need the Companion. A first install starts the daemon directly and does not need
either App-side path.

The daemon has no boot service and is not started by the system. A reboot starts the App process;
the Companion's automatic path is the normal daemon start after such a start, subject to the
activation conditions, unless the device boot was suppressed or the period already has an attempt.
The platform constraints are in [06-engineer-mode](../primitives/06-engineer-mode.md) and
[12-acl](../primitives/12-acl.md).

The exact activation, marker, mirror and suppression contracts are in [app](../implementation/app.md),
[daemon](../implementation/daemon.md) and
[bootstrap-helper](../implementation/bootstrap-helper.md). The staged activation path is in
[activation](../idea/activation.md).
