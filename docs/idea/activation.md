# Daemon activation

**Intent.** The managed daemon comes back without root and without a boot service. The main
Companion starts it automatically for the marked managed profile through the vendor engineering
mode; the managed Primary can show a manual direct command; first install starts it directly; an
installation update replaces it directly. A deliberate stop is respected, and an automatic attempt
is not repeated in the same boot and package period. The daemon's main ensure is gated by the
actual main Companion installation, and activation performs no boot-network check.

```mermaid
flowchart LR
  config["Primary auto-activation intent"] -->|"device policy"| ensure["daemon main ensure"]
  ensure -->|"mirror"| mirror["main-user auto-activation mirror"]
  ensure -->|"gate: main Companion installed"| gate["missing: record policy, write nothing"]
  mirror --> auto["Companion automatic path"]
  marker["managed-profile marker"] --> auto
  cond["Companion role, accessibility, unlocked,<br/>no daemon, no attempt, boot not suppressed"] --> auto
  auto -->|"vendor engineering-mode page"| start["daemon for the marked managed profile"]
  manual["Primary Status page<br/>manual direct command"] -->|"operator runs the command"| start
  first["first install"] -->|"direct start"| start
  update["installation update"] -->|"direct replacement"| start
  start --> attach["daemon attaches; success signal"]
  stop["deliberate stop"] -->|"write boot suppression"| block["automatic start blocked for that boot"]
```

> 构想 → Intent：the Primary owns the activation intent, the daemon mirrors it and gates the main
> ensure on the installed Companion, the Companion may start the marked target, and the daemon's
> attach is the success signal.

## Rough assembly

The automatic-activation intent lives in the Managed Primary's product configuration and travels
in the device policy. The Status page switch edits that intent and requires a connected daemon; the
daemon's main ensure writes the intent into the main-user mirror; the Companion reads the mirror
and holds no product file. The product default of enabled is the intent the daemon mirrors; a
missing or unrecognised mirror is disabled.

The main ensure applies the recorded policy to the main user only and uses the actual main
Companion package as its gate; the App's setup intent is not the gate. While the main Companion is
missing it records the policy for the later install but writes nothing. When the Companion is installed, the ensure reconciles
the Assistant entry, accessibility, the VPN gates and always-on selection, the auto-activation
mirror and the other main-user policy outputs. A per-item failure is logged and the other items
continue; the ensure writes no managed-profile setting.

The App-side paths and their roles:

- **Companion setup** is the only operation that creates a missing main Companion. It requires a
  recorded Primary policy, installs or registers the main Companion, applies the main policy,
  restarts the main ensure and verifies the gates while its protection window is active. The proof
  covers the main package, accessibility, Assistant, the auto-activation mirror and, when the VPN is
  enabled, the VPN gates; the rest of the main policy converges through the main ensure.
- **Installation update** replaces only existing placements, including the main Companion when it
  exists, and schedules a direct daemon replacement from the managed installed path. It writes no
  suppression and does not use the automatic path.
- **Main-side removal** stops the main ensure and clears the main-user mirror and tekit's main-user
  settings; **managed-profile deletion** stops the main ensure, clears the mirror and the marker,
  and lets the daemon exit. Neither writes the suppression or an attempt mark.
- **First install** starts the daemon directly and writes no suppression or attempt.

The start paths:

- **First install** starts the daemon directly for the managed target; the daemon's attach is the
  success signal.
- **Manual** is a Status-page action on the Managed Primary. The page shows the direct command for
  the Primary's managed user and opens the vendor engineering-mode page for a person to run. It
  uses no accessibility automation; the vendor page is a launcher, not a result channel. It writes
  no script and no attempt mark; the Managed Primary exposes no separate direct-activation control
  or accessibility settings link.
- **Restart or automatic** is the Companion's path after a reboot or a daemon absence. The
  Companion waits for an unlocked screen and the connected accessibility service. The automatic
  check requires the Companion role, the auto-activation mirror explicitly enabling automatic
  activation, a valid managed-profile marker, no attached or running daemon, no attempt mark for
  the current boot and package period, and no boot suppression. It starts the daemon for the
  marker's user through the vendor engineering mode and never falls back to the main user. The
  accessibility service also triggers the check when it connects or the user presents an unlocked
  device; daemon death and the Companion launcher tap trigger the same check, and the launcher tap
  attempts it before opening the dock trampoline.
- An automatic start writes the period's attempt mark before the automation begins. A failed or
  stopped daemon is not retried automatically in that period. A package replacement begins a new
  boot and package period, so a later absence is eligible for one attempt again.

A deliberate stop writes the current boot count before stopping. The Companion treats that boot
as suppressed; a missing, malformed or unreadable marker, another boot, or a failed suppression
read does not suppress, and a failed suppression write does not block the stop. A restart, an
installation update and either removal action write no suppression.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Configure | The Primary sends the activation intent; the daemon mirrors it to the main user | The mirror matches the policy | A missing mirror leaves automatic activation disabled |
| Setup | Companion setup installs or registers the main Companion, applies policy and restarts the main ensure | The setup proof passes, including the auto-activation mirror, and the setup intent records completion | A missing policy or failed proof leaves the setup intent `PENDING`; completed side effects stay |
| Automatic start | The Companion checks its conditions and starts the marked target | The daemon attaches | A missing condition does nothing; the attempt mark blocks a repeat in the period |
| Manual start | The Primary shows the direct command and opens the engineering-mode page | The daemon attaches | The page is not a result channel; a missing APK or command reports without a start |
| Stop | The daemon writes the boot suppression and stops | Later automatic checks read the boot as suppressed | A failed suppression write does not block the stop |
| Update or restart | The daemon is replaced from the managed installed source | The same managed target is served and reattaches | A failed replacement leaves the running daemon serving |

## Failure and fallback

When the Companion's automatic path cannot run, the Primary's manual command remains the operator
path; a missing accessibility service does not remove it. Without a valid marker the automatic
path has no target and does nothing. The manual path targets the Primary's own managed user and
is not gated by the marker. The daemon's attach is the only success signal; the engineering-mode
page is not a result channel. If the first install is interrupted before Companion setup creates
the main Companion, there is no main Companion, main accessibility or Companion automatic path;
the remaining paths are a bootstrap rerun, the explicit setup from a connected Managed Primary,
and the manual Status command. Boot is not an ordered cross-user sequence: the Primary's boot
starts no daemon, policy push or main ensure, the Companion's boot after unlock may start the
daemon from the mirror, marker and suppression, and the daemon can bring the Primary up through
its bridge provider.

First install's direct start is in [first install](first-install.md); the update's direct
replacement is in [update](update.md); the removal roles are in [removal](removal.md). The
activation and main-ensure boundaries are in
[Activation](../architecture/README.md#activation) and
[Device policy and main ensure](../architecture/README.md#device-policy-and-main-ensure); the exact
conditions are in [app](../implementation/app.md) and [daemon](../implementation/daemon.md).
