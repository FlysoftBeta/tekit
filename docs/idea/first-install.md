# First install

**Intent.** An unprovisioned device gets the managed profile, both user installs and a running
daemon without root, driven from the host. The App has no in-app onboarding, no main-user data
import and no automatic rollback of a partial install.

```mermaid
flowchart LR
  host["host installer"] -->|"push APK and optional appConfig"| shell["device helper (uid 2000)"]
  shell -->|"engineering page: self row and whitelist"| row["tekit MDM row and whitelist"]
  shell -->|"install Companion"| mainapp["main-user Companion"]
  shell -->|"engineering page: profile helper (uid 1000)"| profile["managed profile created or adopted"]
  shell -->|"install Primary"| primary["managed-profile App"]
  shell -->|"start with appConfig"| primary
  shell -->|"engineering page: daemon command"| daemon["daemon for the managed target"]
  shell -->|"storage, VPN AppOp, accessibility"| companion["Companion configured"]
  host -->|"verify installs, marker, daemon"| done["first install complete"]
```

> 什么招数/效果（Intent）：one host-driven run provisions the profile, both Apps and the managed
> daemon; the App and the Companion take over later starts.

## Preconditions

- A device visible to the host over adb, with the lock screen dismissed and the user unlocked.
- The vendor engineering mode and the OEM mdmservice present.
- A main user that can hold a managed profile, and a profile state the helper can create or adopt.
- The signed App APK, the host installer toolchain, and an optional installer `appConfig`.
- For the VPN rewriter, the release certificate input configured for the build and package.

The exact host configuration, timeouts and commands are in the host runbook
[boot/README.md](../../boot/README.md) and in
[implementation/bootstrap-helper.md](../implementation/bootstrap-helper.md).

## Device provisioning

The device helper runs as the shell user and drives the vendor engineering-mode page for the
commands that must run as uid 1000. It uses the shell package context for settings and AppOps
attribution. The phases are:

1. **Self registration and whitelist.** Write tekit's own main-user MDM row from the pushed APK
   metadata, then merge `app.tekit` into the main-user install whitelist. Success means the row
   query finds the package and the whitelist contains it.
2. **Main Companion install.** Install the same APK into the main user with a shell-owned session
   and read the main user's system package list for the profile helper.
3. **Profile setup.** Run the uid 1000 profile helper from the installed main-user APK. It creates or
   adopts the managed profile, writes the marker and waits for the profile to be ready. Success
   means the helper reports a child profile user id; a conflict or timeout leaves the marker and
   profile in place for diagnosis.
4. **Managed App install.** Install the same APK into the managed profile, read its source directory
   from that user's package view, grant its storage permissions and its VPN AppOp.
5. **Managed Primary start.** Start the managed Primary with the installer `appConfig` extra. The
   App validates and applies that extra only to a fresh product record; the helper does not decode
   it, and the Companion receives no extra.
6. **Daemon start.** Submit the direct daemon command for the managed target on the engineering
   page and wait for the process. The target is the managed profile that the profile helper selected.
7. **Companion configuration.** Grant the main Companion its storage permissions and VPN AppOp and
   enable its accessibility service. The Companion is not the daemon start path for the first
   install.

Ordering matters: the profile exists before the managed App install; the managed App and its VPN
AppOp exist before the managed Primary starts; the managed Primary exists before the daemon starts;
the main Companion is configured after the daemon is started. The exact install-session, uid and
engineering-mode constraints are in [03-install](../primitives/03-install.md),
[06-engineer-mode](../primitives/06-engineer-mode.md),
[07-hidden-api](../primitives/07-hidden-api.md) and [12-acl](../primitives/12-acl.md).

## Activation after first install

The first install starts the daemon directly. It does not write the deliberate-stop suppression and
does not record an automatic-activation attempt. When the daemon is absent later, the Companion's
automatic path can start it for the marker's managed user, subject to the conditions in
[activation](../architecture/activation.md): the accessibility service, an unlocked screen, the
auto-activation mirror, no daemon, no attempt in the period and no boot suppression. The Primary's
manual activation page is available as the operator path. Both paths are limited to a managed
target; neither falls back to the main user.

The automatic activation intent comes from the managed Primary's app configuration through the
daemon's main-user mirror. The installer `appConfig` configures the managed Primary, not the
Companion; the Companion reads only the main-user mirror. The initial daemon start does not need
that mirror.

## Success and verification

A first install is complete when the main Companion is installed, the profile marker names the
ready managed profile, the managed App is installed in that profile, the daemon for that profile is
running and attached, and the main Companion's storage, VPN AppOp and accessibility are configured.
The host checks the main install, the marker, the managed App and the daemon process.

## Failure boundaries and fallback

- A row or whitelist failure stops before any install; rerun.
- A main install failure can leave the row present and the package absent; rerun reuses the row and
  the whitelist.
- A profile conflict reports the state and leaves the marker and profile in place; the main
  Companion may already be installed. Resolve the profile or marker state and rerun. There is no
  automatic adoption of an unmarked profile and no automatic repair.
- A managed install or managed Primary start failure leaves the earlier phase's results in place;
  rerun after fixing the cause. The existing marker and profile are reused.
- A daemon that does not appear fails the bootstrap; rerun after checking the marker, the managed
  user and the daemon log. The first install does not record an automatic activation attempt for
  this path.
- An invalid `appConfig` is logged and ignored by the managed Primary; the install is not undone. A
  missing, unreadable or oversized file fails earlier, before the row is written.
- Staged APK and appConfig files are removed after the run, including on failure. The script and
  log files stay under the device's shared path for diagnosis.

There is no automatic uninstall, automatic profile deletion or partial-install rollback. A rerun is
the retry path, and it requires an unlocked device and a valid profile state. Successful first
install is followed by normal operation and, later, by the installation update in
[update](update.md).

The ownership and lifecycle boundaries are in [processes](../architecture/processes.md),
[ownership](../architecture/ownership.md) and
[profile lifecycle](../architecture/profile-lifecycle.md). The device path is in
[bootstrap-helper](../implementation/bootstrap-helper.md); activation is in
[app](../implementation/app.md) and [daemon](../implementation/daemon.md).
