<a id="发布"></a>

# Release

A tekit release archive contains the signed APK, host installer and Rewriter, the Rewriter certificate material, usage instructions and checksums. The product version identifies the release and the App and Daemon builds. Android package metadata uses the fixed name `tekit` and code `110`. The same release supports [first install](first-install.md) and [installing an update](update.md).

```mermaid
flowchart LR
  build["Build the signed APK"] --> verify["Verify the signer and release inputs"]
  verify --> archive["Package the APK and host tools with checksums"]
  archive --> local["Complete archive and numbered volumes"]
  local --> publish["Upload on explicit request"]
  publish --> github["GitHub complete archive and checksum"]
  publish --> gitee["Gitee volumes, checksums and instructions"]
```

> **Intent** Deliver the APK and its matching host tools in one verifiable release and let the user choose when to change the version or publish it.

<a id="构建与校验"></a>

## Build and verify

Packaging checks the APK's signer, the required Rewriter material and the archive contents. The device and host Rewriters use the certificate material supplied with the release. The APK signing key and OEM SDK configuration are build inputs. A successful build produces the complete archive, numbered volumes and checksums locally.

<a id="上传范围"></a>

## Publish

Publishing requires an explicit request. GitHub receives the complete archive and its checksum and keeps a release for each version. Gitee receives the numbered volumes, their checksums and their instructions, and carries the current version.

[Build implementation](../implementation/build.md) · [Release packaging and publishing](../implementation/release.md)
