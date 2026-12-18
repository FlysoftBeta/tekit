# tekit documentation

tekit is one App installation that runs as a Managed Primary in a managed profile, with a Companion
process in the main user, one uid-1000 daemon serving that managed profile and the fixed main-user
scope, and a host-driven first install. The root [README](../README.md) is the project entry.

Documentation is split by what a page is allowed to answer. A page links to the layer that owns a
fact instead of restating it.

| Layer | Answers | Writes | Does not write |
| --- | --- | --- | --- |
| [Primitive](primitives/README.md) | What the platform and OEM allow, require and do | APIs, permissions, provider columns, formats, fixed response assets, OEM pitfalls | Product roles, ownership, lifecycle, plans, wire methods, UI |
| Idea | What the product is for and how it is roughly assembled | Intent, the smallest set of moves, staged paths, success and failure signals | Method tables, DTOs, internal order, code paths, scripts |
| Architecture | What exists together, who owns it and where its boundaries are | Roles, scopes, ownership, lifecycle, invariants, failure boundaries | DTO fields, method tables, handler order, class or file names |
| [Implementation](implementation/protocol.md) | What the code and contracts are now | Endpoints, DTOs, method tables, frames, code paths, commands, scripts, UI structure | Product intent, ownership arguments, platform API copies |

A concept has one idea home and one architecture entry; implementation holds its exact contract.
Primitive files stay self-contained for the platform capabilities they describe. A page in one layer
links the others; it does not copy their content. The single architecture page is
[architecture/README.md](architecture/README.md): it carries the roles, scopes, ownership, state
model, primitive composition, business paths, failure boundaries and limits.

## Map

| Dimension | Idea | Architecture | Implementation |
| --- | --- | --- | --- |
| Installation, roles and ownership | [activation](idea/activation.md), [profile](idea/profile.md), [update](idea/update.md) | [installation and roles](architecture/README.md#installation-and-roles), [ownership](architecture/README.md#ownership) | [daemon](implementation/daemon.md), [app](implementation/app.md), [state](implementation/state.md), [bridge](implementation/bridge.md) |
| Managed profile and first install | [profile](idea/profile.md), [first install](idea/first-install.md) | [bootstrap](architecture/README.md#bootstrap) | [bootstrap-helper](implementation/bootstrap-helper.md), [installation](implementation/installation.md) |
| Companion setup and setup intent | [first install](idea/first-install.md), [update](idea/update.md) | [setup intent](architecture/README.md#companion-setup-intent), [Companion setup](architecture/README.md#companion-setup) | [installation](implementation/installation.md), [app](implementation/app.md), [protocol](implementation/protocol.md) |
| Activation and system entry | [activation](idea/activation.md) | [activation](architecture/README.md#activation), [system entry](architecture/README.md#system-entry) | [app](implementation/app.md), [ui](implementation/ui.md), [daemon](implementation/daemon.md) |
| Main ensure and device policy | [activation](idea/activation.md), [mdm](idea/mdm.md) | [Device policy and main ensure](architecture/README.md#device-policy-and-main-ensure) | [daemon](implementation/daemon.md) |
| VPN and rewriter | [vpn](idea/vpn.md) | [VPN](architecture/README.md#vpn), [primitive composition](architecture/README.md#primitive-composition) | [vpn-runtime](implementation/vpn-runtime.md), [bridge](implementation/bridge.md), [rewriter-runtime](implementation/rewriter-runtime.md) |
| OEM catalogue and application list | [mdm](idea/mdm.md) | [OEM catalogue](architecture/README.md#oem-catalogue-and-application-list), [own row and refresh](architecture/README.md#own-row-install-whitelist-and-catalogue-refresh) | [mdm](implementation/mdm.md), [protocol](implementation/protocol.md) |
| Main-side removal and profile deletion | [removal](idea/removal.md) | [main-side removal](architecture/README.md#main-side-removal), [managed-profile deletion](architecture/README.md#managed-profile-deletion) | [removal](implementation/removal.md), [ui](implementation/ui.md), [protocol](implementation/protocol.md) |
| Installation update | [update](idea/update.md) | [installation update](architecture/README.md#installation-update) | [installation](implementation/installation.md), [app](implementation/app.md), [protocol](implementation/protocol.md) |
| Display | — | [display](architecture/README.md#display) | [daemon](implementation/daemon.md), [ui](implementation/ui.md) |
| Forced-offline recovery | — | [forced-offline recovery](architecture/README.md#forced-offline-recovery) | [daemon](implementation/daemon.md) |
| Failure boundaries and limits | — | [failure boundaries and limits](architecture/README.md#failure-boundaries-and-limits) | — |
| Release | [release](idea/release.md) | — | [release](implementation/release.md), [build](implementation/build.md) |

## Shortest reading path

1. Read [architecture/README.md](architecture/README.md) once: what runs, which users are targets
   and scopes, who owns each state, how the platform primitives are composed, the setup intent
   model, and the business paths with their failure boundaries.
2. Pick the dimension in the map above; read its idea for intent, its architecture section for
   boundaries, and its implementation page for exact contracts.
3. Read [failure boundaries and limits](architecture/README.md#failure-boundaries-and-limits) after
   the dimension you are working on.

For first install, start at [first install](idea/first-install.md), use
[bootstrap-helper](implementation/bootstrap-helper.md) for the device path and
[boot/README.md](../boot/README.md) for the host runbook. For a release, start at
[release](idea/release.md).

## Primitive and host references

- Platform and OEM capabilities: [primitives](primitives/README.md), including
  [provider](primitives/01-provider.md), [mdmservice](primitives/02-mdmservice.md),
  [install](primitives/03-install.md), [OEM API](primitives/04-api-server.md),
  [device state](primitives/05-state.md), [engineering mode](primitives/06-engineer-mode.md),
  [hidden APIs](primitives/07-hidden-api.md), [OEM MDM routes and response assets](primitives/08-rules.md),
  [system Context](primitives/09-system-context.md), [bridge](primitives/10-bridge.md),
  [rewriter and transport](primitives/11-rewriter.md) and [ACL](primitives/12-acl.md).
- Node.js host tooling (installer, rewriter and release packaging) and its package-local runbook:
  [boot/README.md](../boot/README.md).
- Release inputs, commands and uploads: [implementation/release.md](implementation/release.md).
