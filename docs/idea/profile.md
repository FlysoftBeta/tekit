# Managed profile

**Intent.** One device gets one managed profile that hosts the Managed Primary. First install
creates or adopts it; normal operation keeps it; the user can explicitly delete it. Provisioning is
managed-only, the product sets and checks no profile owner, and there is no automatic repair,
rollback or adoption of an unmarked profile.

```mermaid
flowchart LR
  install["first install (managed-only)"] -->|"pushed APK profile helper<br/>App package policy"| profile["managed profile created or adopted<br/>marker written"]
  profile -->|"install the base APK"| primary["Managed Primary"]
  primary -->|"daemon target"| daemon["daemon serves the profile"]
  daemon -->|"normal operation"| keep["profile stays"]
  primary -->|"explicit delete"| gone["target profile deleted<br/>daemon exits after confirmation"]
  gone -->|"main Companion, row and whitelist stay"| mainstay["main side stays"]
  gone -.->|"new first install"| profile
```

> 构想 → Intent：provision once as a managed profile, serve the same profile, and make deletion an
> explicit separate action with no profile owner and no automatic repair.

## Rough assembly

First install is the only profile-creation path. The host pushes the App APK; the uid-1000 profile
helper runs from that pushed APK with the App's packaged managed-profile package policy. It
creates the managed profile and writes the marker, or adopts an already-marked profile without
changing the marker, waits for the profile to be ready and reports the user id. The helper owns the marker. A conflict changes nothing; a created profile
stays on failure for diagnosis and a rerun reuses it. No profile owner is set or queried.

The install is managed-only. The bootstrap installs the App into the profile after the profile
exists; it installs no main Companion, writes no main-user MDM row and verifies only the managed
profile/marker, the managed App and the daemon. The main Companion is assembled separately by the App-side Companion setup
after the managed Primary starts and its daemon attaches. An installation update replaces only the
placements that exist.

The daemon starts for the managed profile and validates that its target is a managed profile of
the main user. Normal daemon and App operation reads the profile facts from the system and the
marker; it does not create, enable, repair or adopt a profile. The main user is a fixed scope of
the daemon, not a second target.

Deletion is the explicit Maintenance operation. The daemon replies, the system deletes the target
profile, the daemon confirms the absence within a bounded window, clears the marker only when it
names the target, clears the auto-activation mirror and exits; the Managed Primary and its product
record go with the profile. The main Companion, its MDM row and the installation's whitelist entry
stay; the forwarder follows a connected daemon, so it is inert after the daemon exits. An absent
target is idempotent: the applicable main-user values are cleared and the daemon exits. A
preflight failure is returned while the daemon keeps serving; a post-reply failure is recorded
while the daemon keeps serving.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Provision | Run the profile helper from the pushed APK; create or adopt, write the marker, wait for ready | The profile is running, unlocked and initialised; the marker names it | A conflict changes nothing; a failure leaves the created profile and marker for diagnosis; rerun after fixing the state |
| Install | Install the base APK into the profile | The managed App exists in the profile user | The profile stays; a later install or rerun retries |
| Start | Start the daemon for the managed profile | The daemon validates the target and attaches the Primary | A non-managed or invalid target is not served; no main-user fallback |
| Operate | Read the profile facts from the system and the marker | The daemon serves the validated target | No runtime creation, repair or adoption |
| Delete | Delete the target profile | The profile is absent and the daemon exits after confirmation | A preflight failure is returned; a post-reply failure is recorded while the service continues |

## Failure and fallback

Provisioning is host-driven and is the only profile-creation path. An operator resolves a marker
or profile conflict and reruns provisioning; there is no in-app onboarding and no automatic
rollback of a created profile. Managed-profile deletion is the explicit Maintenance action with its
own confirmation. Once deleted, the profile is created again only by a new first-install
provisioning run.

If the user also wants the main Companion removed, main-side removal runs before the profile
deletion; after deletion the Managed Primary is gone, so the platform uninstall is the remaining
path for the main Companion. This is an order boundary of two independent actions, not an automatic
cascade.

The installation and role model is in
[installation and roles](../architecture/README.md#installation-and-roles); the profile
provisioning is in [Bootstrap](../architecture/README.md#bootstrap); deletion is in
[Managed-profile deletion](../architecture/README.md#managed-profile-deletion) and
[Main-side removal](../architecture/README.md#main-side-removal); the main-side assembly is in
[Companion setup](../architecture/README.md#companion-setup). The device path is in
[bootstrap-helper](../implementation/bootstrap-helper.md) and the deletion contract is in
[removal](../implementation/removal.md). The staged intent pages are [first install](first-install.md),
[removal](removal.md) and [update](update.md).
