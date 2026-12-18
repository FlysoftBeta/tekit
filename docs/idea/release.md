# Release

**Intent.** Produce one reproducible, self-contained package from the project root that carries the
App, the host tools and the device/host rewriter certificate under one version identity. Building,
changing the version and uploading are separate decisions; building never uploads, and uploading
happens only on explicit request.

```mermaid
flowchart LR
  inputs["private inputs<br/>signing key, certificate,<br/>OEM SDK properties"] --> build["build the release APK"]
  build --> verify["verify the signer and<br/>the embedded rewriter key"]
  verify --> package["stage host tools, certificate,<br/>update APK, notes and checksums"]
  package --> archive["write the archive<br/>and Gitee volumes"]
  version["version bump<br/>its own commit"] --> build
  archive --> github["GitHub: archive + checksums"]
  archive --> gitee["Gitee: volumes, current version"]
  boundary["build/package boundary:<br/>no upload"] -.-> build
  upload["explicit upload request"] -.-> github
  upload -.-> gitee
```

> 构想 → Intent：one signed package with one version identity; building, versioning and uploading
> are separate decisions.

## Rough assembly

The release is one self-contained package built from the project root. It carries the release APK,
the host boot tools, the combined rewriter certificate, the package documentation and the
checksums under one root so the host installer can find the App and the certificate. The combined
rewriter certificate is a private input and part of the package; it is not committed. The signing
keystore, signing properties and OEM SDK properties are private inputs and never enter the package
or the repository.

The package process builds the release APK, verifies that its signer matches the configured
signing key, checks that the APK carries the rewriter private key, regenerates the host rewriter's
mock data from its assets, stages the package files, writes the checksums, writes the archive and
splits it into Gitee volumes. The script never uploads and never reads upload credentials from the
environment. A build failure produces no uploadable archive; a signer or embedded-key mismatch
stops packaging.

The App and the daemon carry the same version identity. A version change is its own commit,
separate from code changes, followed by a rebuild and a branch push before a release. The package
itself is an installation update candidate: the same package, signer and non-downgrade rules apply
when it is installed, so packaging does not bypass the update checks.

## Staged path

| Phase | Move | Success signal | Failure boundary |
| --- | --- | --- | --- |
| Inputs | Provide the signing key, certificate and OEM SDK properties; have the build toolchain and host tools | Every required input is available | A missing or wrong private input fails packaging; secrets stay out of the repository |
| Build | Assemble the release APK | A signed release APK exists | A build failure leaves no packaged release |
| Check | Verify the signer, the embedded rewriter key and the host rewriter data | The signer and key checks pass | A mismatched signer or a missing embedded key stops packaging |
| Package | Stage the APK, host tools, certificate, notes and checksums; write the archive and volumes | The archive and volumes carry checksums | A failed staging phase produces no uploadable archive |
| Version | Bump the shared version in its own commit, rebuild and push the branch before a release | The App and daemon identity is the same version | A version bump is not mixed into a feature commit |
| Upload | On explicit request, upload the archive to GitHub and the volumes to Gitee | Only the enumerated assets are attached | Uploads are separate from building; Gitee keeps only the current version |

## Version and update boundary

The App and the daemon carry the same version identity. A version change is its own commit,
separate from code changes, followed by a rebuild and a branch push before a release. The release
package is an installation update candidate; the same package, signer and non-downgrade rules
apply when it is installed on a device, so packaging does not bypass the update checks. See
[update](../architecture/README.md#installation-update) and [update](update.md).

## Failure and fallback

Building a package does not create or upload a release. The user explicitly requests upload; the
release then attaches only the enumerated assets: the whole archive and its outer checksums on
GitHub, and the volumes with their checksums and readme on Gitee. Gitee keeps the current version;
GitHub keeps its releases. Retrying an upload removes same-name attachments of the current release
first. The script refuses a signer or key mismatch rather than producing an uploadable package. The
keystore, signing properties, OEM SDK properties and temporary notes are never uploaded.

The device install path built on the package is in [first install](first-install.md); the update
that consumes the package's APK is in [update](update.md). The exact build, package and upload
commands are in [implementation/release](../implementation/release.md) and [implementation/build](../implementation/build.md).
