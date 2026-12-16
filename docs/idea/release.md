# Release

**Intent.** Produce one reproducible, self-contained package from the project root that carries the
App, the host boot tools and the rewriter certificate, with one version identity. Building is
allowed at any time; uploading and changing the version are explicit actions.

```mermaid
flowchart LR
  inputs["private inputs<br/>signing key, certificate,<br/>OEM SDK properties"] --> build["build release APK"]
  build --> verify["verify signer and<br/>embedded rewriter key"]
  verify --> package["stage boot tools, certificate,<br/>update APK, checksums"]
  package --> archive["archive and Gitee volumes"]
  version["version bump<br/>separate commit"] --> build
  archive --> github["GitHub: archive + checksums"]
  archive --> gitee["Gitee: volumes, current version"]
```

> 什么招数/效果（Intent）：one signed package with one version identity; building, versioning and
> uploading are separate decisions.

## Rough assembly

The release is one self-contained package built from the project root. It contains the release APK,
the host boot tools, the combined rewriter certificate and the package documentation, all under one
root so the host installer can find the App and the certificate. The release certificate is a
private input and part of the package; it is not committed. The signing keystore and the OEM SDK
properties are private inputs and never enter the package or the repository.

The package process builds the release APK, verifies that its signer matches the configured signing
key, checks that the APK carries the rewriter private key, regenerates the host rewriter's mock
data from its assets, stages the package files, writes checksums, and splits the archive into Gitee
volumes. The script never uploads and never reads upload credentials from the environment. The
exact commands, private input paths, output layout and volume commands are in
[implementation/release.md](../implementation/release.md); the host installer and rewriter are in
[boot/README.md](../../boot/README.md).

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Inputs | Provide the signing key, certificate and OEM SDK properties; have the build toolchain and host tools | Every required input is available | A missing or wrong private input fails packaging; secrets stay out of the repository |
| Build | Assemble the release APK | A signed release APK exists | A build failure leaves no packaged release |
| Check | Verify signer, embedded rewriter key and host rewriter data | Signer and key checks pass | A mismatched signer or missing embedded key stops packaging |
| Package | Stage the APK, host tools, certificate, notes and checksums; write the archive and volumes | Archive and volumes with checksums | A failed staging phase does not produce an uploadable archive |
| Version | Bump the shared version in its own commit, rebuild and push the branch before a release | Both App and daemon identity are the same new version | A version bump is not mixed into a feature commit |
| Publish | On explicit request upload the archive to GitHub and the volumes to Gitee | Only the enumerated assets are attached | Uploads are separate from building; Gitee keeps only the current version, GitHub keeps its releases |

## Version and upgrade boundary

The App and daemon carry the same version identity. A version change is its own commit, separate
from code changes, followed by a rebuild and a branch push before a release. The release package
itself is an installation update candidate; the same package/signer and non-downgrade rules apply
when it is installed on a device, so packaging does not bypass the update checks. See
[update](../architecture/update.md) and [update](update.md).

## Manual flow and fallback

Building a package does not create or upload a release. The user explicitly requests upload; the
release then attaches only the enumerated assets: the whole archive and its checksums on GitHub, and
the volumes with their checksums and readme on Gitee. Gitee keeps the current version; GitHub keeps
its releases. Retrying an upload removes same-name attachments of the current release first. The
script refuses a signer or key mismatch rather than producing an uploadable package. The keystore,
signing properties, OEM SDK properties and temporary notes are never uploaded.

The device install path built on the package is in [first install](first-install.md); the update
that consumes the package's APK is in [update](update.md). The exact build, package and upload
commands are in [implementation/release.md](../implementation/release.md) and the package-local
host runbook is in [boot/README.md](../../boot/README.md).
