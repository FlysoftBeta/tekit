# Managed profile

**Intent.** One device gets one managed profile that hosts the Managed Primary. First install
creates or adopts it, normal operation keeps it, and a user can explicitly delete it. No profile
owner and no automatic profile repair.

```mermaid
flowchart LR
  install["first install"] -->|"create or adopt"| profile["managed profile"]
  profile -->|"install the Primary"| primary["Managed Primary"]
  primary -->|"daemon target"| daemon["daemon serves the profile"]
  daemon -->|"normal operation"| keep["profile stays"]
  primary -->|"managedProfile.delete"| gone["profile gone"]
  gone -.->|"new first install"| profile
```

> 什么招数/效果（Intent）：provision once, serve the same profile, and make deletion an explicit
> separate action.

## Rough assembly

A first-install helper creates or adopts the marked managed profile and waits for it to be ready
before the managed App is installed. The marker rules, adoption cases and conflicts are owned by
[profile lifecycle](../architecture/profile-lifecycle.md).

The managed Primary is installed into the profile after the profile exists. The main Companion is
installed separately in the main user. The daemon starts for the managed profile and validates that
its target is a managed profile of the main user. Normal daemon and App operation does not create,
enable, repair or adopt a profile; it reads the profile facts from the system and the marker.

Deletion is the explicit Maintenance operation owned by [removal](../architecture/removal.md); it
removes the target profile and the marker. The main Companion and tekit's main-user registration
stay.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Provision | Create or adopt, write marker, wait for ready | Profile running, unlocked and initialized; marker names it | A conflict or timeout leaves the profile and marker in place; rerun after fixing the state |
| Install | Install the Primary into the profile | The managed App exists in the profile user | The profile stays; a later install can retry |
| Start | Start the daemon with the profile as target | The daemon validates the target and attaches the Primary | A non-managed or invalid target is not served; no main-user fallback |
| Operate | Read profile facts from the system | The daemon serves the validated target | No runtime creation or repair |
| Delete | Delete the target profile | Profile absent; daemon exits after confirmation | A preflight failure is returned; a post-reply failure is recorded while the service continues |

## Manual flow and fallback

First install is host-driven and provisioning is its only profile-creation path. An operator resolves
a marker or profile conflict and reruns provisioning; there is no in-app onboarding and no
automatic rollback of a created profile. Managed-profile deletion is the explicit Maintenance
action with its own confirmation. Once deleted, the profile is created again only by a new
first-install provisioning run.

The profile's role, target and session boundaries are in [processes](../architecture/processes.md)
and [profile lifecycle](../architecture/profile-lifecycle.md). The device path and exact contracts
are in [bootstrap-helper](../implementation/bootstrap-helper.md),
[installation](../implementation/installation.md) and [removal](../implementation/removal.md).
