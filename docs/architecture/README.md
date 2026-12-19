# tekit architecture

This page is the architecture entry: what exists together, who owns it, how the platform primitives
are composed, how the installation and its intent are modeled, and where each business path starts
and stops. The other layers hold the rest: intent and the staged moves in [idea](../idea/first-install.md),
exact contracts and code paths in [implementation](../implementation/daemon.md), and platform/OEM
capabilities in [primitives](../primitives/README.md).

## Installation and roles

tekit is one App installation, `app.tekit`, with one package identity, one signer and one build
version across the device. The code is device-wide; a user placement does not carry its own version.
Android installs the package per user, so the installation has two placements and a runtime role is
resolved for each App process.

| Placement | Process | Runtime role | What it owns |
| --- | --- | --- | --- |
| Managed placement | App process inside the managed profile | `PRIMARY` (Managed Primary) | The only product UI, the single persisted product record, the setup intent, the VPN product state and core, and the actions on the installation |
| Main placement | App process in the main user | `COMPANION` (Companion) | The main-user session, the forwarder, automatic daemon activation, and the Assistant entry; it keeps no product file and no VPN switch |

A non-main user that sees only its own profile is `UNSUPPORTED` and exposes no product surface. A
role is a runtime fact derived from the process's Android user and the public profile list; it is
never persisted as product state. The main user is an Android user and a fixed scope, not an App
role.

The daemon is one uid-1000 process per instance, started for one managed target, with the main user
as a fixed secondary scope. The daemon has no boot service and no root. It owns the target-user
session, the fixed main-user scope, the system services, the OEM provider access, installation and
profile deletion actions, the main-user policy outputs, display, and the held main-user TUN. It
persists no product file. Its bounded operation journal for a forced-offline setup window lives in
the main-user system settings (see [Forced-offline recovery](#forced-offline-recovery)); it is
operation recovery, not product state.

There is no profile owner in the model: the product neither sets nor checks one. There is no per-user
App version: a placement reports the same installation build. The Managed Primary is the product
source of truth; the Companion and the daemon do not keep a second product record.

```mermaid
flowchart LR
  host["host bootstrap<br/>one-shot"] -->|"pushed APK"| helper["profile helper<br/>uid 1000"]
  helper -->|"create or adopt, marker"| managed
  subgraph managed["managed profile (daemon target)"]
    primary["Managed Primary<br/>PRIMARY runtime role<br/>product record, UI, VPN core"]
  end
  subgraph main["main user (fixed scope)"]
    companion["Companion<br/>COMPANION runtime role<br/>no product file"]
  end
  primary ---|"primary session"| daemon["tekit-daemon<br/>uid 1000"]
  companion ---|"companion session"| daemon
  daemon -->|"main scope"| main
  primary -.->|"policy and setup intent"| daemon
```

> 思路：one installation with two user placements, one managed-target daemon and one fixed main
> scope; the Managed Primary owns the product, the daemon owns the main-user outputs, and the
> Companion consumes them.

## Ownership

A fact has one owner. The App turns user intent into product state and policy; the daemon turns
that policy into main-user system state and holds the resources only it can hold; the Companion
consumes the main side; the OEM provider is the catalogue authority.

| State | Owner | Boundary |
| --- | --- | --- |
| Product record: configuration, VPN intent, managed apps, MDM scope, install claims, application-list blocklist, display state, update record, log filter, setup intent | Managed Primary (`PRIMARY` role) | The Companion and Unsupported roles read and write no product file; the daemon never reads it |
| Automatic-activation intent | Managed Primary configuration, carried in the device policy | The switch requires a connected daemon; the daemon writes the main-user mirror; the Companion reads the mirror, and a missing or unrecognised mirror is disabled |
| Main-user settings, policy outputs, main ensure loop, Assistant, accessibility, VPN gates and auto-activation mirror | Daemon, through the fixed main scope, from the Primary's policy | The App supplies policy and actions; the daemon performs the writes |
| Main-user display baseline and live density trial timer | Daemon main scope | The Primary persists the trial record; the daemon owns the live timer and rollback |
| Managed profile existence and its main-user marker | Profile helper creates or adopts the profile and writes the marker; the daemon deletes the profile and clears the marker | No profile owner; the daemon creates or repairs no profile |
| Managed placement | Bootstrap installs the App into the profile; an installation update replaces it; the profile deletion removes it with the profile | The main placement is a separate package installation in the main user |
| Main Companion placement | Companion setup creates it; an installation update updates it only while it exists; main-side removal removes it | No other operation creates the main placement |
| tekit's own main-user MDM row | Daemon, from the shared installation build | Written only while the main placement exists or Companion setup is installing it |
| Install whitelist entry of the installation | The bootstrap ensures it at first install; the framework install primitive ensures it for later install and update; upper removal operations remove it | It is an installation property, not a main-row property |
| OEM catalogue | OEM mdmservice provider | The App decides management scope and reviews catalogue changes; the daemon reads and writes rows |
| Managed-app installs and the system-app store | App owns the intent and selected entries; the daemon executes the package operations | Catalogue rows and installed packages are separate facts |
| VPN product intent, profile, rules, rewriter and core | Managed Primary | The Companion has no VPN switch, profile or rewriter of its own |
| Main-user VPN gates, always-on selection and main display | Daemon main scope, from the Primary's policy | The Companion follows the selection; it does not set policy |
| Companion forwarder TUN and its token | Companion creates the descriptor and token | The daemon holds one offered descriptor and gives the core a duplicate |
| Main-user TUN lease | Daemon, until replacement, withdrawal or exit | The core takes a duplicate; the daemon keeps its hold |
| Automatic activation attempt | Companion, in device-protected storage for the current boot and package period | Not product state and not in the product record |
| Boot suppression after a deliberate daemon stop | Daemon writes the current boot count; the Companion reads it | A restart, an update and either removal action do not write it |
| Setup forced-offline recovery journal | Daemon, in the main-user system settings of its fixed scope | A bounded operation journal restored by the next setup before a new capture; not product state and not a daemon product file |
| Daemon runtime state: sessions, target, policy in memory, ensure loop, display baseline and trial, held TUN, log streams | Daemon process memory | Lost on exit; rebuilt from sessions and pushed policy |

The main scope is the fixed main-user resource set of a daemon instance: main-user settings, the
main-user package and installer services, the main display, the main ensure engine, the OEM
catalogue, the install whitelist, and the helper-policy rows. It exists for every daemon instance
and is selected by what an operation does, not by a request parameter. The main scope is not a
second product owner. The daemon target is the managed profile; a request selects neither the
target nor the scope.

The exact state schema, runtime owners and wire contracts are in [state](../implementation/state.md),
[daemon](../implementation/daemon.md) and [protocol](../implementation/protocol.md). The platform
facts behind the main-user state are in [05-state](../primitives/05-state.md) and
[02-mdmservice](../primitives/02-mdmservice.md).

## Primitive composition

A platform primitive answers what the platform allows. A product capability group composes those
primitives; it is a boundary in this page, not a new platform primitive. The platform primitives
stay in [primitives](../primitives/README.md).

| Product composition | Composed of | Does not own | Platform primitive |
| --- | --- | --- | --- |
| Framework install and uninstall | Install whitelist entry, then one PackageInstaller session for base plus splits; uninstall removes the whitelist entry and uninstalls the package | It writes no catalogue row and owns no catalogue refresh; the row is a separate MDM write | [03-install](../primitives/03-install.md), [02-mdmservice](../primitives/02-mdmservice.md) |
| MDM application list | Provider CRUD reads and writes, then the MDM-service catalogue refresh; the plan/apply composition commands only the selected changes | It does not install or uninstall packages; the self row's borrowed display identity is a self-row policy, not generic CRUD | [02-mdmservice](../primitives/02-mdmservice.md), [04-api-server](../primitives/04-api-server.md) |
| MDM device policy | The Primary's policy is pushed to the daemon; the main scope ensures accessibility, VPN gates, Assistant, auto-activation mirror, helper-policy rows, DocumentsUI and persistent apps; a one-shot VPN restore runs on the switch-off transition | It does not own the VPN intent, the profile or the setup protection window | [05-state](../primitives/05-state.md), [02-mdmservice](../primitives/02-mdmservice.md) |
| Rewriter | The product switch lives in the product record; the App publishes the VPN configuration; the core builds the rewriter policy per request; local-policy assets and the local-admin window stay device-side | It does not hold product state; the host rewriter is a separate host tool | [11-rewriter](../primitives/11-rewriter.md), [08-rules](../primitives/08-rules.md) |
| Profile, bridge and ACL | The uid-1000 profile helper runs from the pushed APK with the App's packaged package policy; App processes attach through the bridge as a primary or companion session; the daemon validates the target and the fixed scope | No profile owner, no daemon target switch, no root, no caller-chosen dock target | [07-hidden-api](../primitives/07-hidden-api.md), [10-bridge](../primitives/10-bridge.md), [12-acl](../primitives/12-acl.md), [06-engineer-mode](../primitives/06-engineer-mode.md), [09-system-context](../primitives/09-system-context.md) |

The framework install primitive always ensures the installation's whitelist entry, including for a
managed-only update whose main placement is absent. The bootstrap install is a separate platform
path: it uses a shell-owned session and a single base APK, while the daemon primitive accepts base
plus splits. No host split feature exists.

## Own row, install whitelist and catalogue refresh

tekit's own MDM row describes the main-user `app.tekit` placement. Its facts are the shared
installation build: the same version, signature, size and MD5 the device-wide code carries. The row
borrows a display identity (name and type) from another named catalogue row and keeps its own icon
empty; that display-identity policy belongs to the self-row composition, not to the catalogue CRUD.

The daemon writes the row only while the main placement exists or Companion setup is installing it:

- Companion setup writes the row before it installs the missing main Companion;
- an installation update writes the target row only when the main placement exists, then rewrites
  it to the installation version read back after the install;
- an application-list apply writes the row only while the main placement is installed; without the
  main placement the apply leaves the catalogue without a self row;
- a main-side removal deletes the row and the installation's whitelist entry when the OEM mdmservice
  is present; a failure before the reply restores them when the main session is attached, and a
  failed post-reply App removal restores them while that session remains.

The install whitelist is a property of the installation. The framework install primitive ensures
the entry for every install or update, including a managed-only update after the main removal. The
main-side removal removes it as the main-side destruction; the generic uninstall removes the
package's entry before uninstalling. A later install or update re-ensures it through the install
primitive. The whitelist is not part of the self row: a catalogue row write or delete does not own
the whitelist, and the install primitive owns its presence for an install.

The catalogue refresh is an MDM-service operation, not part of the install primitive. The
compositions that change MDM-visible state call it explicitly: row write and row delete, the
self-row write, the application-list apply, the install and update compositions, Companion setup,
and the main-side removal. The framework install primitive and the bootstrap shell install do not
refresh. The refresh has no completion signal; the next provider read decides.

There is no stored self-registration flag. The row in the provider and the main package read are
the facts; a daemon restart loses nothing and a stale flag cannot disagree with the catalogue.

## Companion setup intent

The Managed Primary's product record carries the three-state setup intent model: pending, done or
removed. It answers whether the product still owes
the main Companion's creation and configuration, not whether the daemon can see a main package.

- pending means a Companion setup is owed. The Primary requests it after a successful handshake
  (the policy push and permission read succeeded) and only in a process that has not already
  requested it while the intent is pending. An empty failure list records done; a failed or
  uncertain reply, or process death, leaves pending, and the same process does not retry
  automatically. A later process can request it again.
- done means the setup completed. An external removal of the main Companion is not re-created
  automatically; only an explicit setup retry changes this state.
- removed means the user removed the main side. A main-side removal writes removed before the
  daemon call and keeps it for every outcome, including a failed or uncertain call; the daemon call
  is not started when the intent cannot be stored. Only the explicit setup retry or a fresh
  installation sets up the main side again.

A missing product record is seeded pending before the installer configuration can write the
record. A record without an intent is treated as done; the model's default is done. The installer
configuration is applied only to a fresh record and preserves the seeded intent.

The Maintenance page offers an explicit setup retry for every recorded intent: it records pending,
clears the process one-shot and drives a handshake. Companion setup is requested only by a handshake
whose policy push and permission read succeeded; an active handshake is awaited and a handshake is
run when the wait did not request the setup, so the retry never bypasses the policy precondition. It
retries a pending setup, restores a removed one, and repairs a done main placement that was removed
outside the product; none of those states creates the main Companion automatically. Companion setup
is the only operation that creates a missing main Companion. An installation update updates only placements that exist, and a
missing main Companion does not block the managed update; the update changes neither the setup
intent nor the main-side creation boundary. The application-list apply does not create the main
placement either.

The intent guides the product's automatic creation. The daemon still gates the main ensure on the
actual main installation: a main package that exists (a delayed removal failure or an external
install) can be configured even when the App records removed. The product response is the existing
removal action, not the intent as a daemon-side barrier.

## Bootstrap

The first install is host-driven and managed-only. The host pushes the APK with an optional opaque
installer configuration; the shell helper and the uid-1000 profile helper from that pushed APK run
once, without root.

1. Read the APK metadata and ensure the installation's whitelist entry.
2. Create or adopt the managed profile from the pushed APK with the App's packaged managed-profile
   package policy; the helper owns the marker and waits for the profile to be ready. A created
   profile stays on failure for diagnosis; a conflict changes nothing.
3. Install the single base APK into the managed profile with a shell-owned session.
4. Grant the managed placement its storage permissions and VPN app op.
5. Start the managed Primary with the optional installer configuration; the App applies it only to
   a fresh product record.
6. Start the daemon for the managed target and wait for the process. The host verifies the managed
   profile and its marker, the managed App, and the daemon process; the main placement is not
   verified and not installed.

The bootstrap installs no main Companion, writes no main-user MDM row, configures no main-user
setting, and runs no boot-network check. The storage grant and the VPN app op go to the managed
placement; the main Companion receives no storage grant and no current Companion path consumes
shared storage. The main Companion and the main-user configuration are
the Companion setup path; the main-user state belongs to the daemon. The bootstrap has no partial
rollback: a failure leaves completed steps (profile, marker, managed install, daemon) in place and
a rerun reuses them. No profile owner is set or queried.

The bootstrap's shell install writes one base APK. The daemon's framework install primitive accepts
base plus splits. That difference is a boundary of the two install paths, not a host feature.

The host installer and device path are in
[implementation/bootstrap-helper](../implementation/bootstrap-helper.md), the host runbook is
[boot/README.md](../../boot/README.md), and the intent is in
[idea/first-install](../idea/first-install.md).

## Business paths

Each path names its owner, its boundary and its failure boundary. A path does not expose steps to
its caller; the caller expresses the operation and the daemon schedules the internal order.

### First install

Owner: host bootstrap with the shell helper and the uid-1000 profile helper. Boundary: the managed
profile, the managed App, its initial placement, the daemon and the first managed daemon start.
Failure boundary: no rollback, no automatic profile repair, and a rerun is the retry path. The
host verifies the managed profile and its marker, the managed App and the daemon process only. See
[Bootstrap](#bootstrap).

### Companion setup

Owner: daemon, on the Managed Primary's request. Boundary: the main user only; the call holds the
exclusive gate for the whole window, so policy, update and removal operations cannot interleave
with the protection and install.

```mermaid
flowchart LR
  app["Managed Primary<br/>pending intent"] -->|"one request"| daemon["daemon"]
  daemon -->|"recorded policy required"| recover["restore previous journal, if any<br/>before a new capture"]
  recover --> capture["capture Private DNS<br/>and main VPN/protection"]
  capture --> journal["write the operation journal"]
  journal --> window["one-shot protection + loopback<br/>Private DNS + exact-UID mdmservice restart"]
  window --> row["self row from installation build"]
  row --> install["install or whitelist<br/>the main Companion"]
  install --> proof["apply main ensure and verify gates<br/>while the window is active"]
  proof --> cleanup["restore captured values, clear journal<br/>restart ensure"]
  cleanup --> app
```

> 思路：one callee-scheduled operation protects the window, installs or registers the main
> Companion, proves the gates under the forced window, then restores what it captured.

Order and boundaries:

1. **Policy precondition.** The main ensure is stopped and the recorded Primary policy is required
   before any protection, Private DNS, install or row write. A missing policy is a setup failure.
2. **Previous journal recovery.** A journal left by an interrupted window is restored at the start
   of the next setup, before a new capture: the captured Private DNS, VPN settings and mdmservice
   are restored, and the journal is cleared only when every restoration succeeds. A failed
   restoration keeps the journal and stops the setup before any new capture, protection, Private
   DNS or install write; the cleanup still restarts the main ensure, which may apply the recorded
   policy.
3. **Capture, journal and protection.** Capture the main Private DNS and main VPN/protection values
   (always-on selection and lockdown, VPN confirmation dialog, mdmservice UID and VPN app op) and
   write them to the daemon operation journal before the first device write. A journal write
   failure stops before protection, Private DNS and install writes; the cleanup still restarts the
   main ensure, which may apply the recorded policy. Then apply the one-shot pre-install protection: clear
   the main always-on selection and lockdown, disable the VPN confirmation dialog and ignore the
   mdmservice VPN app op.
4. **Forced offline.** Force the main Private DNS to a loopback resolver, kill the OEM mdmservice
   by its exact main-user UID and wait for it to restart under that resolver. This window is
   setup-only; it is not a device policy output.
5. **Row and main placement.** Write the self row from the shared installation build, then either
   install the missing main Companion from the managed installed APK through the framework install
   primitive or, when it exists, ensure only the whitelist and refresh the catalogue. The shared
   device-wide code is not installed twice.
6. **Post-install proof.** Apply the recorded main policy, restart the main ensure and read the
   state back while the window is still active: the main package matches the installation build,
   accessibility is enabled, the Assistant entry is the Companion dock, the auto-activation mirror
   matches the policy regardless of the VPN policy, and, when the policy keeps the VPN enabled, the
   VPN app op is allowed, the always-on selection names tekit with lockdown, the confirmation
   dialog is disabled and the mdmservice VPN app op is ignored. The proof covers only these outputs;
   USB debugging, Bluetooth, DocumentsUI, alwaysRunApps and persistent apps are steady-state ensure
   outputs, not setup proof. A pass that logs failures is not proof; the read-back is the proof.
7. **Cleanup.** Restore the Private DNS when it was changed; restore the captured VPN settings
   unless the post-install VPN protection was verified in this run; restart the mdmservice after
   the DNS restore. The journal is cleared only when those restorations succeed; a restore or clear
   failure keeps the journal and is reported. Then restart the main ensure when the main Companion
   is installed.

Success is an empty failure list, which the App records as done. A failure leaves pending and
the process does not retry automatically; the main ensure loop retries convergence, and the user can
retry explicitly. A missing policy, a failed install, a failed proof or a failed cleanup item is
reported as a setup failure. Completed side effects (row, install) are kept; there is no rollback.
The proof governs cleanup ownership: the captured VPN settings are kept only when the protection
was actually verified, not merely because the policy asks for VPN. The exclusive gate keeps the
policy from changing while the proof is read.

```mermaid
flowchart TB
  fail["failure or process death"] --> pending["App intent stays pending"]
  pending --> retry["later process handshake<br/>or explicit retry"]
  success["empty failures"] --> done["App intent done"]
  install["row and install already done"] --> kept["kept; no rollback"]
  proof["gate read-back fails"] --> pending
  keep["verified VPN protection stays"] --> cleanup["Private DNS and mdmservice restored"]
  unverified["unverified protection"] --> restore["captured VPN settings restored"]
```

> 思路：a failed or dead setup keeps pending and keeps its completed row and install; only an
> empty failure list records done.

### Activation

Owner: the Companion for the automatic App-side path; the Managed Primary owns the
automatic-activation intent and the manual Status command. Boundary: the automatic path targets
the marked managed profile and never the main user; the manual path targets the Primary's own
managed user. Failure boundary: a missing condition does nothing, one automatic attempt is made per
boot and package period, and a deliberate stop suppresses that boot.

```mermaid
flowchart LR
  config["Primary auto-activation intent"] -->|"device policy"| ensure["daemon main ensure"]
  ensure -->|"mirror"| mirror["main-user mirror"]
  mirror --> companion["Companion automatic path"]
  marker["managed-profile marker"] --> companion
  conditions["accessibility, unlock, no daemon,<br/>no attempt, boot not suppressed"] --> companion
  companion -->|"engineering-mode page"| start["daemon for marked target"]
  primary["Primary Status page<br/>manual command"] --> start
  bootstrap["first install"] --> start
  update["update or restart"] --> start
```

> 思路：the Primary owns the activation intent, the daemon mirrors it, the Companion may start the
> marked managed target, and the daemon's attach is the success signal.

The automatic path requires the Companion role, a connected accessibility service, an unlocked
screen, no attached or running daemon, the main-user mirror explicitly enabling automatic
activation, a valid marker, no attempt mark in the current boot and package period, and no boot
suppression. It starts the daemon for the marker's user through the vendor engineering-mode page. A
missing, malformed or unreadable marker leaves no target; there is no main-user fallback. The
mirror is only the main-user delivery of the Primary's product intent: the product intent defaults
to enabled, the main ensure writes the mirror, and the Companion follows only the written value; a
missing or unrecognised mirror is disabled. The attempt mark is written only by an automatic
activation, before the automation starts, and a failed or stopped daemon is not retried
automatically in that period.

The automatic check is triggered by boot and first unlock, accessibility connect, user present,
daemon death, and the Companion launcher tap; the launcher tap attempts the automatic path before
it opens the dock trampoline. The App declares no package-replaced product receiver.

Boot has no explicit cross-user order. The Primary's boot arms only its core VPN watch; it starts
no daemon, pushes no policy and runs no main ensure. The Companion's boot, after unlock, reads the
mirror, marker and suppression and may start the daemon. The daemon's bridge can open either
placement's exported bridge provider and bring that process up, including the Primary. The
placements therefore depend on each other at boot without a guaranteed sequence.

The manual path is a Managed Primary Status-page action: it shows the direct command for the
Primary's own managed user and opens the vendor engineering-mode page for a person to run. The page
is a launcher, not a result channel; the daemon's attach is the success signal, and the path does
not use accessibility automation. The manual command writes no script and no attempt mark. The
Managed Primary exposes no separate direct-activation control or accessibility settings link; the
manual entry is this Status-page command. The first install starts the daemon directly and records
no attempt. An installation update or daemon restart schedules a direct replacement for the same
managed target and writes no suppression.

A deliberate daemon stop writes the current boot count before stopping; the Companion treats that
boot as suppressed. A missing, malformed or different marker does not suppress, and a failed
suppression write does not block the stop. A reboot starts the App process, not the daemon; the
Companion's automatic path is the normal daemon start after a reboot, subject to the conditions.
A restart, an update and either removal action do not write the suppression. If the first install
is interrupted before Companion setup creates the main Companion, there is no main Companion, main
accessibility or Companion automatic path; the available paths are a bootstrap rerun, the explicit
setup from a connected Managed Primary, and the manual Status command.

The exact activation, marker, mirror and suppression contracts are in
[implementation/app](../implementation/app.md), [implementation/daemon](../implementation/daemon.md)
and [implementation/bootstrap-helper](../implementation/bootstrap-helper.md); the staged path is
[idea/activation](../idea/activation.md).

### Device policy and main ensure

Owner: the Primary owns the policy intent; the daemon's main scope owns the writes. Boundary: the
main ensure applies the recorded policy to the main user only; it writes nothing before the first
policy arrives and runs no pass while the main Companion is not installed, although it still
records the policy for the later install. Its gate is the actual main package, not the App's setup
intent.

The ensure loop reconciles accessibility, the App's VPN app op, always-on VPN and lockdown, the VPN
icon, the Assistant entry, USB debugging and Bluetooth helper-policy rows, DocumentsUI, the VPN
confirmation dialog, persistent apps and the auto-activation mirror. The Assistant entry points to
the Companion's dock trampoline; the main user's assist gesture therefore reaches the Companion
even though the real dock lives in the Managed Primary. The VPN gates only write while the policy
keeps the VPN enabled. A policy change triggers a pass; a failure in one item is logged and the
other items in the pass continue. The main ensure never writes the managed profile's settings.

The setup protection window is separate from the device policy: it is one-shot and runs only inside
Companion setup, while the ensure loop owns the steady-state policy outputs. The one-shot VPN
restore runs on the switch-off transition; the loop does not run it. The exact policy, ensure and
restore contracts are in [implementation/daemon](../implementation/daemon.md) and
[implementation/vpn-runtime](../implementation/vpn-runtime.md).

### Installation update

Owner: the Managed Primary requests it; the daemon performs it. Boundary: it replaces `app.tekit`
in the placement that exists, under one installation identity, and restarts the daemon from the
managed installed path. It never creates a missing main Companion and never changes the setup
intent.

```mermaid
flowchart LR
  pkg["composite update package"] --> app["Managed Primary<br/>validates candidate"]
  app -->|"one request with the APK"| daemon["daemon"]
  daemon -->|"main present"| main["main placement:<br/>update Companion"]
  daemon -->|"main absent"| managed["managed placement only"]
  main --> managed
  managed --> restart["daemon restart from the<br/>managed installed path"]
  app --> record["update record<br/>settled from the installed build"]
```

> 思路：one installation update replaces only existing placements and restarts the same managed
> target; the App records the update and judges completion by the installed managed build.

The candidate must be the same package, the same signer and not a lower version than each
installed placement. The target version is at least the maximum of the installed managed and main
versions, so a retry after a partial update cannot lower the placement that reached a higher
version. The App records the update before the request and settles it from the installed managed
build; the daemon keeps no update record. A lost reply is not treated as a definite failure, and a
later observation of the target build turns a premature failure into completion.

When the main placement exists, the update writes the target self row, installs the main Companion
from the request through the framework install primitive, reads the installed build back, rewrites
the row, refreshes the catalogue, installs the managed placement from the main installed source and
schedules the restart. When the main placement is absent, it installs the managed placement from the
request through the same primitive, which ensures the installation whitelist, refreshes the
catalogue and writes no main row and no main Companion; the managed install does not wait for the
main side.

Failure boundaries: a preflight refusal writes nothing; a failure before the managed install
restores the main row only while the main session attached at the start still exists, otherwise
the target row stays; a failure after the main install keeps the installed main build and records
the managed readback, and restarts when the readback proves the target build. There is no rollback
to the previous build. A persistent App process is refused before any write. A version mismatch
between the App and daemon is reported and starts no restart. The update removes no profile, no
main Companion and no VPN split.

The exact update flow is in [implementation/installation](../implementation/installation.md) and
[implementation/app](../implementation/app.md); the staged path is [idea/update](../idea/update.md).

### Main-side removal

Owner: the daemon, on the Managed Primary's request. Boundary: the main user only; the managed
profile, the managed apps, their catalogue rows and the daemon's service stay. Before the call the
App records removed, so the product does not create the main side again automatically; the intent
stays removed for every outcome.

```mermaid
flowchart LR
  app["Managed Primary<br/>writes removed"] --> daemon["daemon main scope"]
  daemon --> stop["stop main ensure"]
  stop --> restore["restore main-user settings<br/>and helper-policy rows"]
  restore --> row["remove self whitelist and row"]
  row --> reply["reply with failures"]
  reply -->|"after reply"| uninstall["remove the main Companion"]
  row --> keep["managed profile, managed apps,<br/>catalogue rows stay"]
```

> 思路：main-side removal removes the Companion and tekit's main-user settings and registration,
> while the managed side and the daemon stay.

The operation stops the main ensure, restores the main-user settings tekit changed (accessibility,
VPN always-on and app ops and confirmation dialog, VPN icon, Assistant, auto-activation mirror,
DocumentsUI, persistent apps, display trial), removes the helper-policy rows, removes the
installation's whitelist entry and self row with the catalogue refresh when the OEM mdmservice is
present, and removes the main App after the reply. The daemon keeps serving because its target is
the managed profile. The operation is idempotent for an already absent App. Both removal actions
require a connected daemon; without one neither action starts, and the Maintenance page points to
the platform settings uninstall for the main Companion. There is no daemon-free removal path inside
the product.

A failure before the reply does not remove the main App, re-asserts the row and whitelist when the
main session is attached, restarts the main ensure and returns the failed items. A failure after
the reply is recorded; a failed App removal restores the registration when the main session is
still attached. The explicit removal action can be retried; the setup intent is not cleared by a
failed removal. The operation writes no boot suppression and no activation attempt.

The exact operation is in [implementation/removal](../implementation/removal.md); the staged path
is [idea/removal](../idea/removal.md).

### Managed-profile deletion

Owner: the daemon, on the Managed Primary's request. Boundary: the daemon's target profile, the
marker that names it and the main-user auto-activation mirror; the main Companion, its row and the
whitelist stay. The daemon replies before the system deletes the profile, confirms the absence over
a bounded window and exits after the confirmation; the Managed Primary and its product record go
with the profile. An absent target is idempotent: the applicable main-user values are cleared and
the daemon exits. No profile owner is checked.

```mermaid
flowchart LR
  app["Managed Primary"] -->|"delete target"| daemon["daemon"]
  daemon -->|"after reply"| gone["target profile deleted"]
  gone --> confirm["bounded absence confirmation"]
  confirm --> marker["clear marker when it names the target<br/>clear main auto-activation mirror"]
  marker --> exit["daemon exits"]
  gone --> keep["main Companion, its row and<br/>whitelist stay"]
```

> 思路：deletion removes the target profile and the values that name it; the main Companion stays
> installed but has no daemon to serve it.

The main Companion stays installed after the profile deletion and is inert: the forwarder does not
establish or keep a full-route TUN without a connected daemon, and the daemon's target is gone. If
the user also wants the main Companion removed, the main-side removal must run before the profile
deletion; after deletion the Managed Primary is gone and its Maintenance action is unavailable, so
the platform uninstall is the remaining path. That order is a boundary of the two independent
operations, not an automatic cascade.

A preflight failure (unreadable profile list, missing system deletion method, target not managed)
is returned and the daemon keeps serving. A failure after the reply, including a profile still
present after the confirmation window, is recorded while the daemon keeps serving. A cleanup
failure after the confirmed deletion is recorded; the daemon still exits because its profile is
gone. The operation touches no main Companion state, no self row, no whitelist and no catalogue
refresh.

The profile lifecycle and exact operation are in
[implementation/bootstrap-helper](../implementation/bootstrap-helper.md) and
[implementation/removal](../implementation/removal.md); the staged path is
[idea/removal](../idea/removal.md).

### System entry

Owner: the main ensure writes the main Assistant entry while the main Companion is installed; the
Companion hosts the Assistant trampoline; the daemon owns the fixed target; the Managed Primary
hosts the real dock. Boundary: the Companion has no product UI and no product state; the dock
request carries no target and is fixed to the managed Primary's dock.

```mermaid
flowchart LR
  assist["main-user Assistant<br/>gesture"] --> tramp["Companion dock entry<br/>trampoline, no UI"]
  tramp -->|"bounded daemon wait"| daemon["daemon<br/>managed target"]
  daemon -->|"fixed component"| dock["Managed Primary<br/>real dock"]
  launcher["Companion launcher"] --> tramp
  primaryLauncher["Primary launcher"] --> settings["Primary settings"]
```

> 思路：the Assistant entry is a Companion trampoline that asks the daemon to open the fixed dock
> in the managed Primary; there is no fallback UI.

The main ensure sets the main user's Assistant component to the Companion's dock entry. The
Companion's dock activity waits boundedly for the daemon and its companion session, forwards the
request and finishes; a daemon that does not become available leaves no UI. The Companion launcher
attempts automatic activation and then opens the same trampoline; the automatic path conditions
apply. The Primary launcher opens the settings page; an Unsupported user opens nothing. The real
dock is composed only in the Managed Primary.

The daemon's dock request is a fixed navigation operation: it carries no component, starts only the
managed target's dock and requires the companion session. It is not an exclusive operation because
it writes no product, catalogue or setting state. The generic activity start from the Primary is a
different operation: it takes a caller-chosen component, acts on the managed target and holds the
exclusive gate as a device operation. The two are intentionally different: one is the Companion's
fixed entry, the other is the Primary's general system action. Neither falls back to a main-user
activity. The fixed target and companion-only access are in the bridge/ACL platform boundaries.

The exact UI and bridge contracts are in [implementation/ui](../implementation/ui.md),
[implementation/daemon](../implementation/daemon.md) and
[implementation/bridge](../implementation/bridge.md).

### VPN

Owner: the Managed Primary owns the VPN product intent, profile, rules, rewriter and core. The
Companion forwards the main user into that one core and has no VPN switch or profile. The daemon
owns the main-user VPN gates, the always-on selection, the main-user TUN lease and the helper
restore.

The main ensure writes the main-user gates while the policy keeps the VPN enabled: the App's VPN
app op is allowed, the mdmservice VPN app op is ignored, tekit is the always-on VPN with lockdown,
the VPN confirmation dialog is disabled and the VPN icon is hidden. These are outputs of the
Primary's policy, not the source of the VPN intent. The Companion's forwarder follows the main
user's always-on selection and VPN consent; it creates the main-user TUN and token and offers the
descriptor. The daemon holds one offered descriptor and gives the core a duplicate; the core keeps
its managed TUN, rules, rewriter and controller. A companion session is required for the main
user's second inbound and its connection-owner lookups.

The setup window is a separate, one-shot protection: it clears the main always-on selection and
lockdown, disables the confirmation dialog, ignores the mdmservice VPN app op, forces Private DNS
to a loopback resolver and restarts the OEM mdmservice by exact UID, then verifies the post-install
VPN gates while that window is active. It restores the captured values unless the gates are
verified. It does not force-stop an arbitrary third-party VPN and does not claim device-level
network isolation; a third-party VPN can still be active, and the loopback Private DNS is a
best-effort offline window. Hard isolation is a platform limit unless a stronger primitive is
chosen.

Turning the VPN off pushes the disabled policy, runs the one-shot main-user restore and stops the
core only when the restore reports no failed item; a failed restore pushes the enabled policy again
and keeps the switch on. Clearing the main always-on selection stops a live forwarder. The
forwarder depends on a connected daemon: without one it establishes no TUN, stops a live TUN and
does not start again until a daemon is available and the selection still names tekit. A daemon
death loses the companion session and the held lease; the core keeps the second TUN only through
its existing duplicate until the channel reports it absent. The Primary's VPN surface is the only
VPN surface; a merged dual-end status is not present.

The exact VPN runtime is in [implementation/vpn-runtime](../implementation/vpn-runtime.md) and
[implementation/bridge](../implementation/bridge.md); the staged path is [idea/vpn](../idea/vpn.md).

### OEM catalogue and application list

Owner: the OEM mdmservice provider is the catalogue authority; the App owns the management scope
and review; the daemon performs provider reads and writes and the application-list plan/apply.
Boundary: a catalogue row and an installed package are separate facts. The catalogue is not part of
the product record.

An application-list sync is a catalogue sync, not an install or uninstall command. The App reads
the OEM login, fetches and decodes the list for the device model and login grant type, and sends
the normalized entries with a keep set. The daemon computes the plan against the provider at call
time; the App reviews and selects changes; the daemon recomputes and applies only the selected
changes, then refreshes the catalogue. A batch is not a transaction; a partial apply is visible and
can be reviewed again. A failed fetch or login changes nothing. The keep set is the managed apps,
the MDM scope and the unresolved install claims, so those packages are not proposed for deletion.

The plan never includes or proposes tekit's own row. The apply writes the self row only while the
main placement exists; without it the apply leaves the catalogue without a self row. tekit's own
row, whitelist and refresh ownership are in [Own row, install whitelist and catalogue
refresh](#own-row-install-whitelist-and-catalogue-refresh).

Managed apps are main-user packages chosen by the App. A managed install writes the catalogue row
and installs the package through the install primitive; the row and the package are separate
writes and the install does not own the row. A system app is installed from its row's download and
stays outside the managed list; a system-app uninstall removes the package and keeps the row. A
managed-app uninstall removes the package and then its row; the generic uninstall removes the
whitelist entry and refreshes and leaves the row to the explicit row delete. tekit itself is
handled by the installation update and the removal operations, not by the generic package paths.

The platform format and OEM API are in [02-mdmservice](../primitives/02-mdmservice.md),
[03-install](../primitives/03-install.md) and [04-api-server](../primitives/04-api-server.md);
the exact catalogue and sync contracts are in [implementation/mdm](../implementation/mdm.md) and
[implementation/protocol](../implementation/protocol.md); the staged path is
[idea/mdm](../idea/mdm.md).

### Display

Owner: the daemon's main scope owns the main-user display density, the measured baseline, the live
trial timer and its rollback; the Managed Primary persists the trial record and drives the
operations. Boundary: the display changes target the main user from the managed Primary. The
platform applies a forced density while the target user is foreground, so the managed UI cannot
show the main-user trial result before the user switches; that boundary is inherent to the target
choice. The device path is not covered by JVM tests and is a platform boundary.

The display baseline is measured once (on the companion attach when absent or on a measurement
request) and is restored on a failed or cancelled trial. The trial uses a bounded timer owned by the
daemon; the App persists the record before applying and clears it only after a successful cancel.
A main-side removal cancels an open trial. The exact display contract is in
[implementation/daemon](../implementation/daemon.md) and [implementation/ui](../implementation/ui.md).

### Forced-offline recovery

The forced-offline/install-protection window is a bounded daemon operation, not product state. Its
recovery record is a daemon operation journal in the main-user system settings owned by the daemon's
fixed scope; the daemon still persists no product file, and the App remains the product source of
truth.

Before the first device write of a setup window the journal records the captured Private DNS and
the main VPN/protection values: always-on selection and lockdown, the VPN confirmation dialog, and
the mdmservice UID and VPN app op. A failed journal write stops the setup before protection,
Private DNS and install writes; the cleanup still restarts the main ensure, which may apply the
recorded policy.

The next Companion setup restores the previous journal before its own capture: it restores the
captured Private DNS, VPN settings and mdmservice, and clears the journal only when all of those
restorations succeed. A restoration or clear failure keeps the journal and is reported; the setup
stops before a new capture, the cleanup still restarts the main ensure, which may apply the
recorded policy, and the App setup intent stays pending. The cleanup of the current
run clears the journal only after its Private DNS, VPN-settings and mdmservice restorations succeed;
a clear failure keeps the journal and is reported. Recovery is a next-setup recovery, not an
automatic daemon-start recovery. A new capture does not overwrite a surviving journal.

The journal is operation recovery for the daemon's fixed main scope, not an installation intent and
not part of the product record. The App's pending tells the product that a setup is owed; the
journal tells the daemon what device values it must restore before a new protection window.

## Failure boundaries and limits

- **Setup partial completion is not rolled back.** A row write or main-install that completed stays
  after a later failure. The App intent stays pending, the main ensure keeps converging, and only
  an empty failure list records done. The cleanup restores the captured values on every path; a
  verified VPN protection is the only reason to keep the captured VPN settings.
- **Setup proof covers the listed gates only.** The post-install proof is the main package and
  version, accessibility, the Assistant entry, the auto-activation mirror and, when the VPN is
  enabled, the VPN gates. USB debugging, Bluetooth, DocumentsUI, alwaysRunApps and persistent apps
  converge through the main ensure and are not setup proof.
- **Boot has no explicit cross-user order.** The Primary's boot arms only its core VPN watch; the
  Companion's boot may start the daemon from the mirror, marker and suppression; the daemon's bridge
  can bring either App placement up through its bridge provider. The placements depend on each other
  at boot without a guaranteed sequence.
- **An interrupted first install before Companion setup leaves no main-side path.** Without the
  main Companion created by setup there is no main accessibility and no Companion automatic
  activation; the remaining paths are a bootstrap rerun, the explicit setup from a connected
  Managed Primary, and the manual Status command.
- **Forced-offline recovery is journalled.** A daemon death inside the window is recovered by the
  main-settings operation journal on the next setup, which restores it before a new capture; the
  journal is cleared only when the restorations succeed and is not overwritten when recovery fails.
  A journal write failure stops before protection, Private DNS and install writes; the cleanup still
  restarts the main ensure, which may apply the recorded policy. The Private DNS loopback is a best-effort
  window for asynchronous OEM activity, not a hard network isolation.
- **Daemon death and the forwarder.** The daemon holds the sessions, the policy, the ensure state
  and the main-user TUN lease in memory. On death the Companion loses the session and the
  forwarder dependency; the forwarder establishes no TUN and stops a live one, and resumes
  following the main always-on selection when a daemon is available again. A forwarder must not
  keep a full-route TUN without a daemon backhaul.
- **Managed-profile deletion and main removal are separate.** If the user wants both, main-side
  removal runs before the profile deletion; after the deletion the Primary is gone and only the
  platform uninstall can remove the main Companion. The main Companion is retained and inert after
  the deletion. Both actions require a connected daemon; without one neither starts and the
  Maintenance page points to the platform settings uninstall for the main Companion.
- **OEM dependence.** Silent install requires the installation whitelist entry and the trusted
  package-installer session identity; the OEM mdmservice, engineering mode, main-settings
  provider, AppOps, and profile APIs are dependencies. A missing or unreadable service is a
  reported failure, not a silent success. The catalogue row and the installed package are separate
  facts, and the catalogue refresh has no completion signal.
- **No profile owner.** The product sets and checks no profile owner. Profile creation and adoption
  are explicit bootstrap work; normal operation creates, repairs or adopts no profile. A conflict
  leaves the profile and marker for diagnosis and a rerun.
- **No per-user version.** The two placements share the device-wide code and build; the daemon has
  no per-user version and no per-user product record. A placement's installed state is read from
  the package service, not stored as product state.
- **Bootstrap installs one base APK.** The shell bootstrap install has no split support; the daemon
  framework install primitive supports base plus splits. No host split configuration exists.
- **The dock request is not an exclusive system action.** The Companion's fixed dock request is
  non-exclusive navigation; the Primary's generic activity start is an exclusive device action
  with a caller-chosen component. The fixed request requires the companion session and the managed
  target; a missing daemon, target or companion session leaves no fallback UI after the bounded
  wait.
- **No stored self-registration flag.** The provider row and the main package read are the facts;
  the daemon holds no self-registration bit that could disagree with the catalogue. A stale row is
  removed by an explicit removal, not by the application-list apply.
- **The setup intent does not gate the daemon.** A removed intent stops the product's automatic
  creation; it does not stop the main ensure from configuring a main package that actually exists
  (a delayed removal failure or an external install). The response is an explicit removal retry.
- **The installation update has no rollback.** A target below either installed placement is
  refused; a partial update can leave one placement newer, and the next update converges the
  placements. The managed install is proven by its installed version, not by the reply.
- **Third-party VPN is not force-stopped.** Setup applies tekit's own gates, the forced-offline
  window and the mdmservice restart; it does not stop an arbitrary third-party VPN. Device-level
  isolation is a platform limit, not a tekit guarantee. The VPN split has one product surface; a
  merged dual-end status is not present.
- **Display is limited to the foreground user.** The main-user density trial cannot be observed in
  the managed UI before the user switch; the display device path remains a platform boundary.
- **Unsettled install claims and catalogue rows.** Install claims have no automatic settlement
  sweep, and the daemon has no catalogue reconcile operation; a claim or a stale row stays until an
  explicit managed-app action. The application-list keep set still includes unresolved claims.
- **Device-only paths.** Cross-user transport, the device rewriter and VPN core/forwarder
  replacement, the after-reply removal and profile-deletion confirmation, the automatic activation
  mirror/engineering-mode path, and the profile deletion with a profile owner present are device
  paths; their platform behavior is not established by JVM tests.

Platform constraints behind these boundaries are in
[07-hidden-api](../primitives/07-hidden-api.md), [05-state](../primitives/05-state.md),
[06-engineer-mode](../primitives/06-engineer-mode.md), [10-bridge](../primitives/10-bridge.md) and
[11-rewriter](../primitives/11-rewriter.md). The exact contracts are in the implementation pages
and the staged paths are in the idea pages.
