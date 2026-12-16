# Ownership

A fact has one owner. The App turns user intent into policy and a stored product record; the daemon
turns that intent into main-user system state and holds the runtime resources that only it can
hold; the Companion consumes the main-user side and carries the forwarder. The OEM provider is the
catalogue authority, not the App.

```mermaid
flowchart TB
  primary["Managed Primary<br/>product record"] -->|"device policy"| daemon["daemon<br/>main scope"]
  daemon -->|"settings, gates, mirror"| mainstate["main-user system state"]
  mainstate -->|"auto-activation mirror"| companion["Companion<br/>runtime only"]
  companion -->|"TUN descriptor and token"| daemon
  daemon -->|"TUN lease"| primary
  bootstrap["bootstrap helper"] -->|"profile and marker"| profile["managed profile facts"]
  daemon -->|"delete profile, clear marker"| profile
  primary -->|"installation update and removals"| daemon
  daemon -->|"catalogue reads and writes"| mdm["OEM MDM provider"]
```

> 思路：the Primary persists the product and states intent; the daemon owns the main-user outputs
> and the resources that do not fit an App process; the Companion consumes the main side; the OEM
> provider owns the catalogue.

## Product state

The App is the only persistent product owner. The Managed Primary holds the product record: the
user configuration, the VPN intent, the managed-app list, the MDM scope, install claims, the
application-list blocklist, display state, the update phase and the log filter. Writes are local to
the App process; the daemon never reads or writes this record.

The Companion and Unsupported roles neither load nor persist the product record. The Companion keeps
a runtime default for its own UI-less roles (the forwarder and activation) and reads the main-user
settings that the daemon writes. A policy change from the Primary reaches the Companion only
through the daemon and the main-user mirror described in [activation](activation.md).

The daemon persists no file. Its sessions, attached package and installer services, current policy,
ensure engine, display baseline and trial timer, held TUN descriptor and log streams are runtime
state. A daemon restart loses all of them; the App re-attaches and pushes policy again.

## Ownership table

| State | Owner | Boundary |
| --- | --- | --- |
| Product record: configuration, VPN intent, managed apps, MDM scope, claims, blocklist, update phase, display trial, log configuration | The Managed Primary (the `PRIMARY` App role) | The Companion and Unsupported roles load no product file; the daemon reads none of it |
| Automatic-activation intent | Managed Primary configuration, carried in the device policy | The daemon writes the main-user mirror; the Companion reads the mirror only |
| Main-user settings, policy outputs, helper rows and the main ensure loop | Daemon, through the fixed main scope, from the Primary's policy | The App supplies policy and actions; the daemon performs the writes |
| Main-user display baseline and live trial timer | Daemon main scope | The Primary persists the trial; the daemon owns the live timer and rollback |
| Managed profile existence and marker | Bootstrap helper creates or adopts the profile and writes the marker; daemon deletes the profile and clears the marker | No profile owner; the daemon does not create or repair a profile |
| Main-user App and managed-profile App installs | Bootstrap installs both; an installation update replaces both; the managed-profile App goes away with its profile | A managed app installed by tekit is a main-user package, not a package in the managed profile |
| tekit's own MDM row and install whitelist | Daemon, from the attached App's build metadata | The main Companion attach asserts the row; removal and update rewrite it |
| OEM catalogue | OEM mdmservice provider | The App decides management scope and reviews catalogue changes; the daemon reads and writes rows |
| Managed-app installs and the system-app store | App owns the intent and the selected entries; the daemon executes the package operations | Catalogue rows and installed packages are separate facts |
| VPN product intent, profile, rules and rewriter | Managed Primary | The Companion has no VPN switch and no profile of its own |
| Main-user VPN gates, always-on selection and main display | Daemon main scope, from the Primary's policy | The main-user Companion follows the selection; it does not set policy |
| Companion forwarder TUN and its token | Companion creates the descriptor and token | The daemon holds one offered descriptor and hands duplicates to the core |
| Main-user TUN lease | Daemon, until replacement, withdrawal or exit | The Primary takes a duplicate; it does not take ownership of the daemon's hold |
| Activation attempt | Companion, in device-protected storage for the current boot and package period | Not product state and not in the product record |
| Boot suppression after a deliberate stop | Daemon writes the current boot count; Companion reads it | A restart or installation update does not write this marker |
| Daemon runtime-only state | Daemon process memory | Lost on exit; rebuilt from sessions and policy |

## Main scope rules

The main scope is the fixed main user (user 0) resource set of a daemon instance: main-user settings,
the package and installer services for main-user operations, the main display, the main-user ensure
engine, the OEM catalogue and the self registration. It exists for every daemon instance and is
selected by what an operation does, not by a request parameter. Operations that act on the main user
use it even though the daemon target is the managed profile: the main-user policy and ensure
outputs, the main display, the main-user VPN restore, the OEM catalogue and main-user package
operations, and the main-side removal.

The main scope is not a second product owner. It is how one daemon instance applies the Primary's
policy to the main user and executes the operations whose effect is on the main user. The daemon's
ensure scope is the main user; it does not write the managed profile's settings. The main ensure has
no policy of its own: it applies the Primary's policy and writes nothing before the first policy
arrives. The installation update is an installation operation across both user installs, not a
choice between the target and the main scope; see [update](update.md).

The daemon's target and the main scope are separate facets: a target is the managed profile whose
Primary is attached, while a scope is the user whose resources an operation addresses. A
request does not select either one.

## Where the ownership rules are applied

- [Processes and roles](processes.md) defines the roles and the fixed main scope.
- [Profile lifecycle](profile-lifecycle.md) owns the profile and marker lifecycle.
- [Activation](activation.md) owns the auto-activation mirror, attempts and suppression.
- [VPN](vpn.md) owns the core/forwarder split and the TUN lease.
- [Removal](removal.md) owns the two removal operations and their scopes.
- [Update](update.md) owns the installation-level replacement of both user installs.
- [MDM](mdm.md) owns the catalogue authority and the self row.
- [Limits](limits.md) lists the unverified and unimplemented boundaries.

The platform facts behind the main-user state are in [05-state](../primitives/05-state.md) and
[02-mdmservice](../primitives/02-mdmservice.md). The exact state schema, store behavior and runtime
owners are in [state](../implementation/state.md) and [daemon](../implementation/daemon.md).
