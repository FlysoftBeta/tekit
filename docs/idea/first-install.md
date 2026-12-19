# First install

**Intent.** An unprovisioned device gets a managed profile, the managed App and a running managed
daemon without root, driven from the host. The main Companion is assembled separately by the
App-side Companion setup after the managed Primary starts. First install has no in-app onboarding,
no main-user data import, no boot-network check and no automatic rollback of a partial install.

```mermaid
flowchart LR
  host["host installer"] -->|"push APK and optional appConfig"| shell["device helper (uid 2000)"]
  shell -->|"ensure the installation's<br/>install whitelist entry"| whitelist["install whitelist entry"]
  shell -->|"engineering page: profile helper (uid 1000)<br/>from the pushed APK, App package policy"| profile["managed profile created or adopted<br/>marker written"]
  shell -->|"install the base APK"| primary["managed-profile App"]
  shell -->|"storage permissions and VPN AppOp"| primary
  shell -->|"start with appConfig"| primary
  shell -->|"engineering page: daemon command"| daemon["daemon for the managed target"]
  host -->|"verify managed profile/marker, managed App and daemon"| done["first install complete"]
  primary -.->|"App-side Companion setup<br/>after the daemon attaches"| companion["main Companion in the main user"]
```

> 构想 → Intent：one host-driven run provisions the managed profile, the managed App and the
> managed daemon; the main Companion belongs to the App-side Companion setup.

## Rough assembly

The host pushes the signed App APK with an optional opaque installer configuration. The device
helper runs as the shell user, reads the APK metadata and ensures the installation's install
whitelist entry. It uses the shell package context for settings and AppOps attribution.

The profile helper runs as uid 1000 from the pushed APK with the App's packaged managed-profile
package policy. It creates or adopts the managed profile, writes the marker, waits for the profile
to be ready and reports the managed user id. The marker and the profile lifecycle belong to the
helper. The profile exists before the managed App install.

The managed App is installed from one base APK into that profile with a shell-owned session, then
granted its storage permissions and VPN AppOp. The managed Primary starts with the optional
installer configuration; the App validates and applies that configuration only to a fresh product
record, and the shell helper decodes no part of it.

The daemon starts for the managed target made by the profile helper, and the host waits for the
process. The daemon is started directly; this path writes no deliberate-stop suppression and
records no automatic-activation attempt. The host verifies the managed profile/marker, the managed
App and the daemon process only. The bootstrap installs no main Companion, writes no main-user MDM row, configures no
main-user policy setting and runs no boot-network check. The installation's install whitelist entry
is ensured as an install-primitive step of this path.

The main Companion is not a first-install step. After the managed Primary starts and its daemon
attaches, the Primary's recorded Companion setup intent drives the App-side Companion setup, which
creates or registers the main Companion and applies the main-user policy. That path is in
[Companion setup](../architecture/README.md#companion-setup) and its intent model is in
[Companion setup intent](../architecture/README.md#companion-setup-intent).

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Provision | Read the pushed APK, ensure the install whitelist entry, run the profile helper from that APK | The managed profile is ready and the marker names it | A conflict changes nothing; a failure leaves the created profile and marker for diagnosis; rerun after fixing the state |
| Managed install | Install the base APK into the profile and grant storage permissions and the VPN AppOp | The managed App is installed in the profile | The profile stays; a later install or rerun retries |
| Primary start | Start the managed Primary with the optional installer configuration | The managed Primary runs; a fresh record receives the configuration | An invalid configuration is logged and ignored; the install is not undone |
| Daemon start | Start the daemon for the managed target and wait for the process | The daemon process exists for that target | A missing daemon fails the run; rerun after checking the marker, the managed user and the daemon log |
| Verify | The host checks the managed profile/marker, the managed App and the daemon process | The managed provision is complete | A rerun reuses the completed profile, marker, install and daemon |

## Failure boundaries

- There is no automatic uninstall, profile deletion, profile repair or partial-install rollback.
  A rerun is the retry path and reuses the completed steps.
- A profile conflict leaves the state for diagnosis; an unmarked profile is not adopted
  automatically.
- A main Companion setup failure belongs to the Companion setup path and leaves the App setup
  intent `PENDING`; the main ensure loop converges and an explicit retry is available.
- No step checks a profile owner, and the host verifies no main-user placement.

The installation and role model is in
[installation and roles](../architecture/README.md#installation-and-roles); the bootstrap
boundary is in [Bootstrap](../architecture/README.md#bootstrap). The device path is in
[bootstrap-helper](../implementation/bootstrap-helper.md) and the package-install contract is in
[installation](../implementation/installation.md). The profile intent is in [profile](profile.md);
the later installation update is in [update](update.md).
