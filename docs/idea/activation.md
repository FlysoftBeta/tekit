# Daemon activation

**Intent.** The managed daemon should come back without root and without a boot service. In normal
operation the main Companion starts it automatically for the managed profile; the Primary can show
a manual command when automation is unavailable; first install and update start it directly. A
deliberate stop is respected, and an automatic attempt is not repeated until the next boot or
package update.

```mermaid
flowchart LR
  config["Primary config"] -->|"policy"| mirror["daemon main ensure<br/>main-user mirror"]
  mirror -->|"read"| auto["Companion automatic path"]
  marker["managed profile marker"] --> auto
  signal["accessibility, unlocked screen,<br/>no daemon, no attempt, no stop"] --> auto
  auto -->|"command for the marker user"| daemon["daemon starts"]
  manual["Primary manual page"] -->|"user runs the command"| daemon
  bootstrap["first install"] -->|"direct start"| daemon
  update["update / restart"] -->|"direct replacement"| daemon
  daemon -->|"primary session then companion session"| signalOK["success"]
  stop["deliberate stop"] -->|"writes suppression"| block["automatic start blocked<br/>for that boot"]
```

> 什么招数/效果（Intent）：one daemon, four start paths, one success signal, and two gates that keep
> a stopped or failed daemon from looping.

## Rough assembly

The automatic enablement moves from the Managed Primary's product configuration into the device
policy, is written by the daemon's main ensure into the main user's setting, and is read by the
Companion. The Companion holds no product file. A missing or unrecognised mirror value means
enabled, matching the product default. See [activation](../architecture/activation.md) for the
ownership.

The Companion automatic path checks the conditions before it drives the engineering-mode page: the
Companion role, a connected accessibility service, an unlocked screen, no attached or running
daemon, no attempt mark in the current period, a valid managed-profile marker and no boot
suppression. It starts the daemon with the Companion's installed APK for the marker's user; it never
falls back to the main user. Starting the automation records the period's attempt. A failed or
stopped daemon is not automatically retried in that period.

A deliberate stop writes the current boot count into the main-user suppression marker. The
Companion treats that boot as suppressed; a missing or malformed marker, another boot, or a failed
read does not suppress. A restart or an installation update does not write the suppression; it
starts a replacement directly or lets the package replacement begin a new period. The boot and
package identity form the attempt period, so a package update makes a new automatic attempt
possible.

The Primary's manual path is on the Status page: it shows the direct command for the Primary's
managed user and opens the vendor engineering-mode page for the user to run it. It does not use the
accessibility automation. The vendor page is only a launcher; the daemon's attach is the success
signal. First install starts the daemon directly and does not need an App-side path.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Configure | Primary sends the activation intent; daemon mirrors it to the main user | Mirror matches the policy | A missing mirror leaves automatic activation enabled |
| Automatic start | Companion checks its conditions and starts the marked target | The companion session attaches after the primary session | A missing condition does nothing; the attempt mark blocks a repeat in the period |
| Manual start | The Primary shows the command and opens the engine page | The daemon attaches | The page is not a result channel; a missing APK or command is reported without a start |
| Stop | The daemon writes the boot suppression and stops | Later automatic checks see the boot suppressed | A failed suppression write does not block the stop |
| Update or restart | The daemon replaces itself from the installed APK | The replacement serves the same target and reattaches | A failed replacement leaves the running instance serving |

## Manual flow and fallback

When the Companion's automatic path is unavailable, the Primary's manual command remains the
operator path; a missing accessibility service does not remove it. The manual path needs the vendor
engineering-mode page and a person to run the command. Without a valid marker the automatic path has
no target and does nothing; the manual path targets the Primary's own managed user and is not
blocked by the marker.

First install's direct daemon start is covered in [first install](first-install.md); the update's
direct restart is covered in [update](update.md). The exact conditions and contracts are in
[app](../implementation/app.md) and [daemon](../implementation/daemon.md). Platform constraints for
the vendor page are in [06-engineer-mode](../primitives/06-engineer-mode.md) and
[12-acl](../primitives/12-acl.md).
