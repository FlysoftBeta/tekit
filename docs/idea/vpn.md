# VPN

**Intent.** One product VPN: the Managed Primary owns the profile, rules, rewriter, switch and the
single core. The Companion adds the main user as a forwarder into that core, not as a second VPN
product, and only while the daemon is available. The main-user TUN is a lease with a token, and
its connection owners are resolved on the main side. Companion setup protects a one-shot
forced-offline window and records it in a daemon operation journal; the journal is operation
recovery, not product state. Third-party VPN apps are not force-stopped.

```mermaid
flowchart LR
  switch["Primary Network switch"] -->|"policy"| daemon["daemon main scope"]
  daemon -->|"gates and always-on selection"| main["main user"]
  main -->|"app.tekit is always-on"| fwd["Companion forwarder"]
  daemon -->|"connected"| fwd
  fwd -->|"main-user TUN + token"| hold["daemon holds one"]
  hold -->|"duplicate + token"| core["Managed Primary core"]
  core -->|"main-user owner query"| daemon
  daemon -->|"resolve on the main side"| fwd
  switch -->|"off: one-shot restore"| daemon
  setup["Companion setup"] -->|"capture, journal, protection, proof"| protect["one-shot forced-offline window"]
  protect -->|"restore; clear only on success"| journal["operation journal"]
  protect -.->|"not product state"| journal
```

> 构想 → Intent：one switch and one core; the main user joins through a forwarded TUN that exists
> only with the daemon, and setup protection is a one-shot operation with its own recovery journal.

## Rough assembly

The Primary's VPN intent drives the VPN. Enabling pushes the enabled policy; the daemon's main
ensure, gated by the installed main Companion, writes the main-user gates and the always-on
selection for `app.tekit`: the App's VPN app op is allowed, the mdmservice VPN app op is ignored,
tekit is the always-on VPN with lockdown, the confirmation dialog is disabled and the VPN icon is
hidden. These gates are outputs of the Primary's policy, not the source of the VPN intent. The
Companion has no VPN switch, profile or rewriter.

The Companion's forwarder follows the main user's always-on selection and VPN consent only while
the daemon is connected. It starts a main-user TUN, tags it with a token and offers the descriptor
to the daemon. The daemon holds one offered descriptor and gives the core a duplicate with the
token. The core keeps its managed-user TUN, rules, rewriter and controller and adds the offered TUN
as a second inbound. A same-token offer is a duplicate; a new forwarder TUN produces a new token
and replaces the second TUN. Without a connected daemon the forwarder establishes no TUN and stops
a live TUN; it resumes when the daemon is available and the selection names tekit.

Connection-owner lookups for the second inbound go from the core through the daemon to the
Companion, which applies the main user's owner rules. A missing bridge, session, answer or a
timeout is unknown and never falls back to managed resolution. A companion session is required for
the main user's second inbound and its owner lookups.

Turning the switch off pushes the disabled policy, runs the one-shot main-user restore and stops
the core only when the restore reports no failed item. A failed restore pushes the enabled policy
again and keeps the switch on. Clearing the main always-on selection stops a live forwarder. A
daemon death loses the companion session and the held lease; the core keeps the second TUN only
through its existing duplicate until the channel reports it absent. The Primary's VPN surface is
the only VPN surface; a merged dual-end status is absent.

## Setup protection and the operation journal

The setup protection window is one-shot and belongs to Companion setup, not to the device policy or to
the VPN switch. A recorded Primary policy is required before the first device write; a missing
policy is a setup failure and writes nothing. A surviving operation journal from an interrupted
setup is restored before a new capture: the captured Private DNS, VPN/protection values and
mdmservice are restored, and the journal is cleared only when every restoration succeeds. A
failed restoration keeps the journal and stops the setup before any new capture or protection
write.

Before the first protection or forced-DNS write, the capture of the main Private DNS and the main
VPN/protection values is written to the daemon operation journal. A failed journal write stops
before protection, Private DNS and install writes; the cleanup still restarts the main ensure, which
may apply the recorded policy. The window clears the main always-on selection and lockdown, disables
the VPN confirmation dialog, ignores the mdmservice VPN app op, forces the main Private DNS to a
loopback resolver, kills the OEM mdmservice by its exact main-user UID and waits for its restart.
It then installs or registers the main Companion, applies the recorded main policy and reads the
gates back while the window is active. The proof governs cleanup: the captured VPN settings are
kept only when the VPN protection is verified in that run; the captured Private DNS is restored
on every path. The journal is cleared only after the restorations succeed; a restore or clear
failure keeps it and reports the failure. The App setup intent stays `PENDING` on a failed setup;
the main ensure loop converges and an explicit retry is available.

The journal is a bounded daemon operation record in the main-user system settings of the daemon's
fixed scope. It is operation recovery for the forced-offline window, not an App or daemon product
file, not product state and not an installation intent. The App's setup intent says whether a
setup is owed; the journal tells the daemon which device values to restore before a new protection
window. There is no automatic daemon-start recovery and no product rollback of an install or row.

The setup does not stop an arbitrary third-party VPN. The window clears tekit's own always-on and
VPN entries, disables the confirmation dialog, ignores the mdmservice VPN app op and forces the
Private DNS resolver; a third-party VPN can remain active. The loopback Private DNS is a
best-effort offline window, not device-level network isolation; hard isolation remains a platform
limit.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Enable | The Primary sets the intent and pushes the enabled policy | Main-user gates and always-on selection match the policy | Without a live daemon the switch cannot be operated |
| Forward | The Companion starts a main-user TUN only while the daemon is connected and offers it with a token | The daemon holds one descriptor and token | Without a daemon the forwarder establishes no TUN and stops a live one; without a Companion the core runs but the main user has no VPN |
| Attach | The Primary takes a duplicate and the core adds the second TUN | The second TUN carries the offered token | A same-token offer is discarded as a duplicate; a new token replaces the second TUN |
| Resolve owners | Main-user queries go through the daemon to the Companion | The Companion returns the package | A missing bridge, session, answer or timeout is unknown; no managed fallback |
| Setup window | Require the recorded policy, restore a surviving journal, capture and write the journal, protect, force the Private DNS, install or register, prove the gates, restore | The gates are verified and the journal is cleared only after the restorations succeed | A failed journal/recovery write stops before protection, DNS or install writes, with cleanup still restarting the main ensure; a failed proof or restore keeps the journal and the setup intent `PENDING`; no rollback |
| Disable | Push the off policy, run the one-shot restore, stop the core on success | Main-user selection and VPN state are restored; the core stops | A failed restore pushes the enabled policy and keeps the switch on |
| Daemon loss | Keep the last known TUN state | The core keeps a descriptor it already holds while the channel is unavailable | The forwarder stops a live TUN without a daemon |

## Failure and fallback

The switch is operated on the Primary's Network page and needs a live daemon. A failed disable
leaves the switch on and reports the failed items; a retry runs the same restore. Without a
Companion the managed core has no forwarder; without the daemon the switch cannot be operated and
the forwarder stops. The operator keeps the daemon attached, changes the switch on the Primary and
reads the failed items if the restore is refused.

The VPN ownership and failure boundaries are in [VPN](../architecture/README.md#vpn), the
composition table is in [primitive composition](../architecture/README.md#primitive-composition),
the setup window is in [Companion setup](../architecture/README.md#companion-setup) and the
journal is in
[Forced-offline recovery](../architecture/README.md#forced-offline-recovery). The exact runtime is
in [vpn-runtime](../implementation/vpn-runtime.md); the descriptor and owner channels are in
[bridge](../implementation/bridge.md); the daemon scope is in [daemon](../implementation/daemon.md).
The setup path is staged in [first install](first-install.md); the installation boundary is
[update](update.md).
