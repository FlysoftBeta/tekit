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

A concept has one idea home and one architecture home; implementation holds its exact contract.
Primitive files stay self-contained for the platform capabilities they describe. A page in one layer
links the others; it does not copy their content.

## Map

| Dimension | Idea | Architecture | Implementation |
| --- | --- | --- | --- |
| Processes, roles and sessions | [activation](idea/activation.md), [vpn](idea/vpn.md) | [processes](architecture/processes.md) | [daemon](implementation/daemon.md), [app](implementation/app.md), [bridge](implementation/bridge.md) |
| Ownership and source of truth | [activation](idea/activation.md), [update](idea/update.md) | [ownership](architecture/ownership.md) | [state](implementation/state.md), [daemon](implementation/daemon.md) |
| Managed profile | [profile](idea/profile.md), [first install](idea/first-install.md) | [profile-lifecycle](architecture/profile-lifecycle.md) | [bootstrap-helper](implementation/bootstrap-helper.md), [installation](implementation/installation.md), [removal](implementation/removal.md) |
| Daemon activation | [activation](idea/activation.md), [first install](idea/first-install.md) | [activation](architecture/activation.md) | [app](implementation/app.md), [bootstrap-helper](implementation/bootstrap-helper.md), [daemon](implementation/daemon.md) |
| VPN | [vpn](idea/vpn.md) | [vpn](architecture/vpn.md) | [vpn-runtime](implementation/vpn-runtime.md), [bridge](implementation/bridge.md) |
| Rewriter and proxy | [vpn](idea/vpn.md) | [vpn](architecture/vpn.md) | [rewriter-runtime](implementation/rewriter-runtime.md), [vpn-runtime](implementation/vpn-runtime.md) |
| Removal | [removal](idea/removal.md) | [removal](architecture/removal.md) | [removal](implementation/removal.md), [ui](implementation/ui.md), [protocol](implementation/protocol.md) |
| Installation update | [update](idea/update.md) | [update](architecture/update.md) | [installation](implementation/installation.md), [app](implementation/app.md), [protocol](implementation/protocol.md) |
| OEM catalogue and application list | [mdm](idea/mdm.md) | [mdm](architecture/mdm.md) | [mdm](implementation/mdm.md), [protocol](implementation/protocol.md) |
| Release | [release](idea/release.md) | — | [release](implementation/release.md), [build](implementation/build.md) |
| Unimplemented and unverified boundaries | — | [limits](architecture/limits.md) | — |

## Shortest reading path

1. [Processes and roles](architecture/processes.md) then [ownership](architecture/ownership.md): what
   runs, which user a target is, and who owns each state.
2. [Profile lifecycle](architecture/profile-lifecycle.md) then [activation](architecture/activation.md):
   how a device reaches a managed profile with a running daemon.
3. Pick the dimension in the map above; read its idea for intent and its architecture for boundaries
   before its implementation for exact contracts.
4. Read [limits](architecture/limits.md) after the dimension you are working on.

For first install, start at [first install](idea/first-install.md) and use
[bootstrap-helper](implementation/bootstrap-helper.md) for the device path. For a release, start at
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
