# VPN

The VPN has one product owner and one core. The Managed Primary owns the VPN profile, rules,
rewriter, master switch and product intent. The Companion adds the main user as a forwarder into
that same core; it has no VPN product state, no switch and no profile of its own. The daemon holds
the main-user TUN lease and the main-user VPN gates.

```mermaid
flowchart LR
  primary["Managed Primary<br/>VPN intent, profile, rules, core"] -->|"VPN-enabled policy"| ensure["daemon main scope"]
  ensure -->|"gates and always-on selection"| mainvpn["main-user VPN state"]
  mainvpn -->|"always-on names app.tekit"| forwarder["Companion forwarder"]
  forwarder -->|"TUN descriptor and token"| daemon["daemon hold"]
  daemon -->|"duplicate lease and token"| primary
  primary -->|"owner query for the main-user TUN"| daemon
  daemon -->|"main-user owner lookup"| forwarder
  primary -->|"vpn.restore on disable"| ensure
```

> 思路：the managed Primary owns the VPN; the Companion forwards the main user's TUN into that one
> core; the daemon owns the main-user gates and the lease between them.

## Split of ownership

The Managed Primary runs the core: it owns the VPN profile, rules, rewriter, master switch and the
VPN core for the managed user. Its VPN service serves the managed user and establishes the managed
TUN. The single core also carries the main-user TUN as a second inbound when the Companion
offers one; the top-level managed TUN, rewriter, controller and secret stay with the core.

The Companion runs as the forwarder for the main user. It reads the main user's always-on VPN
selection; while that selection names `app.tekit` and the App holds VPN consent, it establishes a
main-user TUN. It tags each TUN with a token and offers the descriptor, then follows the selection
and withdraws the descriptor when its TUN stops. It owns no VPN profile, rules, rewriter, switch or
product intent. Without a Companion the core serves the managed user; the main user has no VPN.

The product switch is the Primary's VPN intent. It is changed by the Primary's Network page. A
system or another-app revocation is reported and does not clear that intent; the core's startup
watch keeps retrying while the supported gates and consent allow a start.

## Main-user gates and the switch

While the VPN is enabled, the Primary pushes a policy with the VPN enabled and the daemon's main
ensure writes the main-user gates: the App's `activate_vpn` op allowed, the OEM mdmservice op
ignored, `app.tekit` selected as the always-on VPN with lockdown, the VPN confirmation dialog
disabled and the VPN icon hidden. These are outputs of the Primary's policy, not the source of the
VPN intent.

Turning the switch off pushes the disabled policy, runs the one-shot `vpn.restore` operation for the
main user, and stops the core only when that operation reports no failed item. The restore clears
the main-user always-on selection and lockdown while tekit is the selected package, restores
the App's and mdmservice's `activate_vpn` ops, and restores the VPN confirmation dialog. Clearing
the always-on selection makes a live Companion forwarder stop. A failed restore pushes the enabled
policy again and keeps the switch on.

`vpn.restore` is one main-scope operation with item-level failures. Its internal stages are not part
of the result and are not a caller-selected plan. The ten-second ensure loop never runs it; the loop
reconciles the enabled state, and the one-shot operation restores the state on the transition off.

## The TUN lease

The Companion establishes a main-user TUN and creates a token for it. It offers the descriptor and
token to the daemon and keeps offering the same token while that TUN lives, so a reconnecting daemon
receives the same lease. A new forwarder TUN produces a new token.

The daemon holds at most one offered descriptor with its token. A same-token offer keeps the held
descriptor and discards the offered duplicate; a different token replaces the held descriptor. The
The core takes a duplicate of the held descriptor together with the token, so the daemon keeps its hold
for later takes. A same-token take is a duplicate and does not reload the core; a different token
replaces the second TUN and re-applies the profile while the top-level managed TUN, rewriter,
controller and secret stay. Withdrawal releases the daemon's hold, and the core detaches a second
TUN whose lease is absent. A temporarily unavailable channel does not remove a descriptor the core
already holds. The descriptor's lifetime belongs to the side that holds it: the Companion keeps its
own TUN until its service stops, the daemon keeps the held descriptor until replacement,
withdrawal or exit, and the core closes the duplicate it took.

## Connection owners

Connection-owner lookups for the managed TUN resolve locally. Lookups for the main-user second TUN
go from the managed core through the daemon to the Companion, which resolves them with the main
user's connection-owner rules and returns the package. This lookup is a typed channel outside the
ordinary request path. The primary session may ask; the lookup requires a companion session. A
missing bridge, unknown package, refusal, missing companion session, failure or timeout is unknown
and does not fall back to managed resolution. The platform constraints for the transport and
process lookup are in [10-bridge](../primitives/10-bridge.md) and
[11-rewriter](../primitives/11-rewriter.md).

## Boundaries

The Primary owns the VPN surface and the Companion has none. The unverified VPN paths are listed in
[limits](limits.md).

The exact VPN runtime is in [vpn-runtime](../implementation/vpn-runtime.md); the descriptor and
owner channels are in [bridge](../implementation/bridge.md). The staged VPN path is in [VPN](../idea/vpn.md).
