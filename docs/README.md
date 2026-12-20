# tekit documentation

Primary runs in the Managed Profile (域内). Companion runs in Main User (域外) and needs a live connection to Primary for its product functions. Both VPNs and local profile package operations can run without Daemon. Main User package operations and the OEM catalogue need a ready Daemon session. See the [glossary](glossary.md) and [Daemon dependency table](architecture/README.md#daemon-dependencies) for the exact prerequisites.

## Where to start

- [Primitives](primitives/README.md) describe the platform interfaces, required identities, data formats and OEM constraints.
- **Ideas** explain the intended outcome of each operation in the table below.
- [Architecture](architecture/README.md) describes state ownership, process lifetimes and what happens when a connection fails.
- [Implementation](implementation/README.md) maps entry points to code, contracts, errors and upgrade constraints.

## By operation

| Operation | Idea | Implementation | Platform reference |
| --- | --- | --- | --- |
| Select the work profile and deploy Primary | [First install](idea/first-install.md) · [Profile ownership](idea/profile.md) | [Bootstrap](implementation/bootstrap-helper.md) | [User and system services](primitives/07-hidden-api.md) |
| Set up Companion in Main User | [Companion](idea/companion.md) | [App runtime](implementation/app.md) · [UX](implementation/ui.md) | [Device settings](primitives/05-state.md) |
| Check the automatic Activation preference | [Activation](idea/activation.md) | [State](implementation/state.md) · [Sessions](implementation/bridge.md) | [Binder](primitives/10-bridge.md) |
| Connect Companion | [Connection](idea/companion.md#connect-companion) | [Network page](implementation/ui.md#network-ui) · [Cross-profile handoff](implementation/bridge.md#cross-profile-handoff) | [Intent routing and URI read access](primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |
| Read Primary’s saved preferences | [Saved preferences](idea/companion.md#view-saved-preferences-from-main-user) | [Preference view](implementation/ui.md#profile-status-sharing-ui) · [Preference reads](implementation/bridge.md#profile-status-sharing) | [Binder](primitives/10-bridge.md) |
| Manage Android packages and MDM entries | [App management](idea/mdm.md) | [Installation](implementation/installation.md) · [Catalogue](implementation/mdm.md) | [Package services](primitives/03-install.md) · [Providers](primitives/01-provider.md) |
| Share one VPN core across users | [VPN](idea/vpn.md) | [VPN runtime](implementation/vpn-runtime.md) · [Rewriter](implementation/rewriter-runtime.md) | [Response assets](primitives/08-rules.md) · [Transport](primitives/11-rewriter.md) |
| Update tekit | [Update](idea/update.md) | [Update and recovery](implementation/installation.md) · [Protocol](implementation/protocol.md) | [Service connections](primitives/10-bridge.md) |
| Remove Companion or delete the Managed Profile | [Removal](idea/removal.md) | [Scope and results](implementation/removal.md) | [User services](primitives/07-hidden-api.md) |
| Build and test a release | [Release](idea/release.md) | [Build](implementation/build.md) · [Emulator tests](implementation/emulator.md) · [Packaging and publishing](implementation/release.md) | — |

The [host guide](../boot/README.md) covers the Node.js installer and host Rewriter configuration.
