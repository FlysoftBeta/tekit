# Processes and roles

tekit has one App installation with two user placements and one privileged daemon. The role names
describe what a process is for; they are not process names and not persisted product state.

```mermaid
flowchart LR
  Host["host installer<br/>one-shot provisioning"] -->|creates or adopts / installs / starts| daemon["tekit-daemon (uid 1000)<br/>target = managed profile"]
  subgraph managed["managed profile (daemon target)"]
    primary["Managed Primary<br/>PRIMARY role<br/>product state, UI, VPN core"]
  end
  subgraph main["main user (fixed secondary scope)"]
    companion["Companion<br/>COMPANION role<br/>no product file, forwarder, activation"]
    mainstate["main-user settings, catalogue, app installs"]
  end
  primary ---|"primary session"| daemon
  companion ---|"companion session"| daemon
  daemon --> mainstate
  primary -.->|"policy and product intent"| daemon
```

> 思路：the managed Primary owns the product; one managed-target daemon owns the fixed main-user
> scope and the system changes; the main Companion is a session and forwarder in that scope.

## The installation

`app.tekit` is one installation identity: one package, signer and build version. The same APK is
installed in the main user and in the managed profile; the two processes resolve different runtime
roles from their Android user. A release replaces both user placements as one installation update;
see [update](update.md).

The main user is an Android user and a fixed scope, not an App role. The main-user App is the
Companion. A non-main user that sees only its own profile is Unsupported and exposes no product
surface.

## Roles

| Role | Where it runs | What it owns |
| --- | --- | --- |
| Managed Primary | App process in the managed profile, `PRIMARY` runtime role | The only product UI, the single persisted product state, the VPN core, the policy intent, and the actions on the installation |
| Companion | App process in the main user, `COMPANION` runtime role | The main-user forwarder, the automatic daemon activation, and the main-user attachment to the daemon; it keeps no product file and no VPN switch |
| Daemon | uid 1000, serves one managed profile | Target-user session, the fixed main-user scope, system services, OEM providers, installs, profile deletion, policy outputs, display, TUN holding and removal/update execution |
| Bootstrap | Host-driven one-shot provisioning: uid 2000 shell helper and uid 1000 profile helper | The first MDM row and install whitelist, the profile, the two App installs, the initial daemon start and the main Companion setup; it is not a long-running role |
| Host tools | Build machine | First-install driving, host rewriter and release packaging; not device processes |

The Managed Primary is the only App process with UI. The Companion and Unsupported roles show no
product page. The daemon holds no persistent product state: the App owns the product record and the
daemon's observations are runtime state.

## Target and scope

A daemon's **target** is the managed profile that hosts the Managed Primary. The target is chosen
when the process starts and is fixed for that instance:

- the first bootstrap starts it for the profile that the profile helper selected;
- the Primary's manual activation starts it for the Primary's own managed user;
- the Companion's automatic activation starts it for the profile marker's user;
- an installation update or a daemon restart starts it for the same managed target.

Before serving, the daemon checks the target against the system's profile list: it must be a managed
profile of the main user. A target that is not a managed profile of the main user is not served. The
main user is never a daemon target, and a daemon does not switch targets after start.

The main user is the fixed secondary scope of every daemon instance, not a daemon target. The
resources it owns, the operations that address it and the state ownership rules are in
[ownership](ownership.md).

## Sessions

The daemon opens the App; the App never binds the daemon. An App process attaches as a session for
the user it runs in:

- the **primary session** is the App in the daemon target (the Managed Primary). It carries the
  product actions and all ordinary daemon operations.
- the **companion session** is the main-user App. It carries the lifecycle queries and the typed
  VPN descriptor and connection-owner channels; generic operations are limited to lifecycle
  queries. The companion bridge opens only after the primary session is published, so no companion
  session is established before a Primary has attached.

A session does not transfer product state to the daemon and does not replace the daemon's target.
The primary session supplies the package and installer services that the daemon uses for the managed
target; the main scope uses the target session's services for main-user operations. A session is
runtime state: a daemon restart loses it and the App attaches again.

## Lifecycle boundaries

tekit-daemon has no Android boot service and no root. The first bootstrap starts it directly; after
that it starts from the Companion's automatic activation, the Primary's manual activation, or its
own update or restart path. A reboot revives the App process, not the daemon; the Companion's
automatic activation is the start path after a reboot when a target and the activation conditions
exist. See [activation](activation.md).

One daemon instance serves one target at a time. A running instance is replaced by a handoff from
the installed APK during an installation update or a restart; a replacement that cannot take over
leaves the running instance serving. The daemon exits on a deliberate stop, on an installation
update after the replacement starts, or after a managed-profile deletion is confirmed. The App
process owns its VPN service; the daemon is not the VPN service host.

The daemon's only cleanup point is the exit path; a failed or killed process leaves no daemon-side
file to clean, and the App attaches again. The target's managed-profile facts are system state:
the daemon reads them, and creating or deleting a profile is a provisioning or explicit removal
operation rather than daemon startup work. See [profile lifecycle](profile-lifecycle.md).

## Boundaries from the platform

The platform constraints behind these roles are in [primitives](../primitives/README.md): the
provider and IPC boundaries in [10-bridge](../primitives/10-bridge.md) and
[12-acl](../primitives/12-acl.md), the vendor engineering mode in
[06-engineer-mode](../primitives/06-engineer-mode.md), and the system Context and hidden user APIs
in [09-system-context](../primitives/09-system-context.md) and
[07-hidden-api](../primitives/07-hidden-api.md).

The exact process, session, bridge and daemon contracts are in
[daemon](../implementation/daemon.md), [app](../implementation/app.md) and
[bridge](../implementation/bridge.md). The state ownership table is in
[ownership](ownership.md).
