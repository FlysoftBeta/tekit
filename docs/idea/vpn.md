# VPN

**Intent.** One product VPN: the Managed Primary owns the profile, rules, rewriter and switch and
runs one core. The Companion adds the main user as a forwarder into that core instead of becoming a
second VPN product. The main user's TUN is a lease with a token, and connection owners for that
TUN are resolved on the main side.

```mermaid
flowchart LR
  switch["Primary Network switch"] -->|"policy"| daemon["daemon main scope"]
  daemon -->|"gates, always-on selection"| main["main user"]
  main -->|"app.tekit is always-on"| fwd["Companion forwarder"]
  fwd -->|"TUN + token"| hold["daemon holds one"]
  hold -->|"duplicate + token"| core["Primary core"]
  core -->|"main-user owner query"| daemon
  daemon -->|"resolve on main side"| fwd
  switch -->|"off: policy, vpn.restore"| daemon
  daemon -->|"always-on cleared"| fwd
```

> 什么招数/效果（Intent）：one switch and one core; the main user joins through a forwarded TUN;
> ownership of the TUN and its owner lookups is explicit.

## Rough assembly

The Primary's VPN intent drives the VPN. Enabling pushes the enabled policy; the daemon's main
ensure writes the main-user gates and the always-on selection for `app.tekit`. The Companion's
forwarder follow watch starts a main-user TUN when the selection names `app.tekit` and VPN consent
is present. It tags that TUN with a token and offers the descriptor to the daemon. The daemon holds
one descriptor and token and gives the Primary a duplicate with the token. The core keeps its own
managed-user TUN and adds the offered TUN as a second inbound. The core, rules, rewriter and
controller stay shared.

Connection-owner lookups for the second TUN go from the core through the daemon to the Companion,
which applies the main user's owner rules. A failure or timeout is unknown; it does not fall back to
managed resolution. A same-token offer is a duplicate; a new forwarder TUN produces a new token and
replaces the second TUN.

Turning the switch off pushes the disabled policy, runs the one-shot main-user restore and stops
the core only when the restore reports no failed item. A failed restore re-enables the policy and
keeps the switch on. The restore clears the main-user always-on selection, so a live forwarder
stops. The details of the gates, lease and failures are in [VPN](../architecture/vpn.md).

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Enable | Primary sets the intent and pushes the enabled policy | Main-user gates and always-on selection match the policy | With no live daemon the switch is op-backed and cannot be changed |
| Forward | Companion starts a main-user TUN and offers it with a token | The daemon holds one descriptor and token | Without a Companion the core runs, but the main user has no VPN |
| Attach | Primary takes a duplicate and the core adds the second TUN | The second TUN carries the offered token | A same-token offer is discarded as a duplicate; a new token replaces the second TUN |
| Resolve owners | Main-user queries go through the daemon to the Companion | The Companion returns the package | A missing bridge, session, answer or timeout is unknown; no managed fallback |
| Disable | Push the off policy, run the restore, stop the core on success | Main-user selection and VPN state are restored; the core stops | A failed restore pushes the enabled policy and keeps the switch on |
| Failure | Keep the last known TUN state | The core keeps a descriptor it already holds while the channel is unavailable | The Primary owns the only VPN surface |

## Manual flow and fallback

The switch is changed on the Primary's Network page and needs a live daemon. A failed disable leaves
the switch on and reports the failed items; a retry runs the same restore. Without a Companion the
managed core has no forwarder, and without the daemon the switch cannot change. The manual operator
flow is therefore: keep the daemon attached, enable or disable from the Primary, and read the failed
items if the restore is refused.

The exact runtime is in [vpn-runtime](../implementation/vpn-runtime.md), and the descriptor and
owner channels are in [bridge](../implementation/bridge.md). Platform constraints are in
[10-bridge](../primitives/10-bridge.md), [11-rewriter](../primitives/11-rewriter.md) and
[05-state](../primitives/05-state.md).
