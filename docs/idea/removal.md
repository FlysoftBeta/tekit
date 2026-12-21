# Removing Companion or deleting the work profile

Primary's Maintenance page presents two destructive actions. Each has its own confirmation and result.

```mermaid
flowchart LR
  ui["Maintenance"] --> main["Remove Companion"]
  ui --> profile["Delete work profile"]
  main --> intent["Set Companion setup to manual only"]
  intent --> check["Check the Main User Always-on VPN provider"]
  check --> restore["Restore Main User settings and clear tekit registration"]
  restore --> remove["Uninstall Companion and verify absence"]
  profile --> preflight["Check the target, deletion authority and Main User Always-on VPN"]
  preflight --> delete["Ask Android to delete the profile and verify absence"]
  delete --> stop["Clear the matching pointer, then stop Daemon"]
```

> **Intent** Let the user remove Companion while keeping the work profile, or delete the work profile while keeping Companion.

## Remove Companion

Primary saves manual-only setup before requesting removal. If tekit is the Always-on VPN provider in Main User, clear that policy in Android settings before retrying. Daemon restores the relevant Main User settings, clears tekit's registration and uninstalls Companion.

Success requires cleanup and a package manager check confirming that Companion is absent. If cleanup or uninstall fails, Daemon attempts to restore registration and policy maintenance. The work profile, its apps and their catalogue entries remain available. Daemon continues running. The user can request [Companion setup](companion.md) again.

## Delete the work profile

Daemon checks the target and requests deletion under Android's user restrictions. If Companion supplies Main User Always-on VPN, clear that policy before deleting the work profile. Once Android confirms absence, Daemon clears the matching profile pointer and exits. Android removes Primary and its data. Companion, its catalogue entry and its installation allowlist entry remain in Main User. Loss of the connection to Primary puts Companion in its idle state and stops VPN forwarding. [VPN policy recovery](../implementation/permissions.md)

Android can stop Primary before it receives the result. If a reply is lost or the outcome cannot be verified, check Android settings before retrying. To perform both actions from Maintenance, remove Companion first. If Daemon is unavailable, Android settings can uninstall Companion in Main User.

See the [work profile lifecycle](profile.md) and [removal contracts](../implementation/removal.md).
