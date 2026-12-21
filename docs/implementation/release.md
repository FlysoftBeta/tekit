<a id="发布"></a>

# Release packaging and publishing

The composite release pairs a signed Android APK with the host installer and Rewriter. Building and packaging produces local artifacts in `develop/release/out/`. Publishing and version changes require explicit authorization and use separate commands. See [Build and test](build.md) for Gradle and test tasks and the [boot suite README](../../boot/README.md) for host configuration and operation.

<a id="签名与私有构建输入"></a>

## Signing and private build inputs

Supply these files locally. The paths are relative to the project root.

| Path | Contents and use |
| --- | --- |
| `develop/release/keystore.properties` | Signing properties `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. Gradle and the packager resolve a relative `storeFile` from the project root. |
| `develop/release/keystore/tekit-release.jks` | Example path for the Android Release signing keystore. Use the keystore specified by `storeFile`. |
| `develop/release/mdm-sdk.properties` | OEM MDM SDK properties `appId`, `appSecret`, and `groupId`. Each missing property produces an empty string in the corresponding `BuildConfig.MDM_SDK_*` field. |
| `develop/release/cert/iflytek.pem` | Combined Rewriter PEM containing a private key and certificate chain. The `:vpn` build embeds it in `BuildConfig.DEFAULT_REWRITER_PEM`, and the packager copies it to `tekit/cert/iflytek.pem`. |

The App build reads the signing and SDK properties. The VPN build reads the Rewriter PEM. Git ignores `develop/release/` and `develop/tmp/`. [App build](../../app/build.gradle.kts) · [VPN build](../../vpn/build.gradle.kts)

Replace the placeholders in `keystore.properties` with the values for the signing keystore. Use forward slashes in `storeFile` and write one `key=value` pair per line.

```properties
storeFile=develop/release/keystore/tekit-release.jks
storePassword=<store-password>
keyAlias=<key-alias>
keyPassword=<key-password>
```

Use the OEM MDM SDK values in `mdm-sdk.properties`.

```properties
appId=<app-id>
appSecret=<app-secret>
groupId=<group-id>
```

## Build and package

Set up the [build environment](build.md#build-environment) and the [private inputs](#signing-and-private-build-inputs). On Windows, the packager uses Node.js 20 or later, a JDK, Android Build Tools 37.0.0 with `apksigner.bat`, and a `tar` that supports zstd. It tries Windows `tar.exe` first and looks on `PATH` if the system executable is missing.

Run the packager from the project root to build and verify the complete archive.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

To reuse a signed Release APK and its matching `output-metadata.json`, pass `--skip-build`. The packager still verifies the signature, stages the files, and checks the archive.

```powershell
node tools/release/package.js --skip-build
```

The [packager](../../tools/release/package.js) runs these steps in order.

1. Run `gradlew.bat :app:assembleRelease` by default. Read the application ID and the first APK entry's filename from `app/build/outputs/apk/release/output-metadata.json`. Require `versionName = tekit` and `versionCode = 110` in that metadata.
2. Stage the APK and verify it with `apksigner`. Require exactly one signer. Use `keytool` to read the configured keystore alias and compare its certificate's SHA-256 fingerprint with the APK signer's fingerprint.
3. Read `productVersion` from the signed APK's `assets/tekit-version.properties`. Require exactly one copy of the asset. The version has three decimal components (`major.minor.patch`), each either zero or a positive integer without leading zeros. Check that the APK DEX contains the `BEGIN PRIVATE KEY` marker.
4. Generate the host Rewriter's built-in response data and stage the boot suite and PEM. Set `../../cert/iflytek.pem` as the certificate path in the staged Rewriter example and configuration module. Check that the staged installer defaults to `update/tekit.apk`, that the Rewriter example and default both resolve to `cert/iflytek.pem`, and that the staged files outside the APK contain no `develop/tmp` references. [Mock generator](../../boot/scripts/build-mocks.js) · [Rewriter example](../../boot/config.example/rewriter.json) · [Rewriter configuration module](../../boot/rewriter/config.js)
5. Write the package README and checksum manifest, then create the archive. Check its required entries and the single `boot/config.example/` directory. Extract the archive and verify its inner manifest. Write the archive checksum and generate the Gitee volumes and their manifest.

The packager reads signing properties from the local file shown above. It uses `JAVA_HOME` to locate the JDK. To find `apksigner.bat`, it checks SDK locations from `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `sdk.dir` in `local.properties`, and `LOCALAPPDATA`, in that order.

<a id="检查产物"></a>

## Inspect the artifacts

The packager writes the following files under `develop/release/out/`. It uses the signed APK's product version and the fixed Android version code in the archive and volume names.

```text
tekit-<productVersion>-110.tar.zst
SHA256SUMS
volumes/
  tekit-<productVersion>-110.tar.zst.00
  tekit-<productVersion>-110.tar.zst.01
  ...
  SHA256SUMS
  README.txt
```

The archive contains one `tekit/` root directory.

```text
tekit/
  boot/                installer/, rewriter/, scripts/, package.json, config.example/, README.md
  cert/iflytek.pem     host Rewriter PEM
  update/tekit.apk     signed Release APK
  README.txt           usage commands, APK SHA-256, and signing certificate fingerprint
  SHA256SUMS
```

The inner `SHA256SUMS` lists `update/tekit.apk`, `cert/iflytek.pem`, and every file under `boot/` in `sha256  path` format. The outer `SHA256SUMS` covers the complete archive. The numbered volumes are at most 90 MiB each. `volumes/SHA256SUMS` covers each volume, and `volumes/README.txt` records the concatenation commands and the hash of the complete archive.

The staged boot suite includes runtime directories, examples, and documentation. It excludes `test/`, `node_modules/`, local `config/`, build and coverage directories, and `boot/rewriter/package.json`. The source tree's Rewriter example and default resolve to the local PEM under `develop/release/`. The staged copies resolve to the PEM inside the package.

Each packaging run recreates the staging, extraction, and volume directories. In the output directory it removes matching release files (`tekit*.zip`, `tekit*.apk`, `tekit*.tar.zst`, and numbered `tekit*.tar.zst` volumes) and rewrites the outer `SHA256SUMS`. Edit the packager or its source templates to change the generated README, files, or checksum coverage.

### Check the package with Primary's update reader

Run the [release package test](../../app/src/test/kotlin/app/tekit/primary/update/ReleasePackageTest.kt) from the project root after packaging. It reads the complete archive and the numbered volumes through Primary's update reader. Both streams must match the signed APK's size, SHA-256, MD5 and signer. The test also checks the package identity, Android version and embedded product version against the current build.

```powershell
$env:TEKIT_RELEASE_DIR = (Resolve-Path -LiteralPath 'develop/release/out').Path
$env:TEKIT_RELEASE_APK = (Resolve-Path -LiteralPath 'app/build/outputs/apk/release/app-release.apk').Path
try {
  .\gradlew.bat :app:testDebugUnitTest --rerun --no-build-cache
  if ($LASTEXITCODE) { throw 'Release package verification failed' }
} finally {
  Remove-Item Env:TEKIT_RELEASE_DIR, Env:TEKIT_RELEASE_APK
}
```

Both paths must be absolute. With both variables unset, the JVM suite skips this artifact check. The packager verifies the reference APK signature with `apksigner`. The JVM test checks that Primary can read the same APK from each distribution format.

<a id="同步版本与准备发布"></a>

## Prepare a release

For an authorized product version change, update `tekitProductVersion` in the [Gradle version catalog](../../gradle/libs.versions.toml) in a dedicated `version:` commit. The [App](../../app/build.gradle.kts) and [Daemon](../../daemon/build.gradle.kts) compile it as `BuildConfig.PRODUCT_VERSION`. The App build also writes it into `assets/tekit-version.properties`. Daemon reports the product version of the APK it started from, and the App requires an exact match during the handshake. [Sessions and versions](protocol.md#sessions-and-versions)

After [building and packaging](#build-and-package), run the following from the project root. It reads the product version from the archive filename in the packager's outer checksum manifest and verifies the archive against that manifest before an authorized upload.

```powershell
$outDir = 'develop/release/out'
$checksum = (Get-Content -Raw "$outDir/SHA256SUMS").Trim()
$entry = [regex]::Match($checksum, '^(?<sha256>[a-f0-9]{64})  (?<archive>tekit-(?<productVersion>(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2})-110\.tar\.zst)$')
if (!$entry.Success) { throw 'Invalid release checksum manifest' }
$archive = Join-Path $outDir $entry.Groups['archive'].Value
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $archive).Hash -ne $entry.Groups['sha256'].Value) {
  throw 'Release archive checksum mismatch'
}
$productVersion = $entry.Groups['productVersion'].Value
$tag = "tekit-$productVersion"
$title = "tekit $productVersion"
$notes = "tekit $productVersion (versionCode 110)"
```

<a id="分发"></a>

## Publish a release

Run these commands after an explicit release or upload request. Replacing assets in an existing release requires explicit authorization.

### GitHub

Publish the complete archive and its outer `SHA256SUMS` from `v2` in `FlysoftBeta/tekit`. GitHub keeps a release for each version.

```powershell
git push origin v2
gh release create $tag -R FlysoftBeta/tekit --target v2 --title $title --notes $notes `
  $archive develop/release/out/SHA256SUMS
```

To replace authorized assets in an existing release, pass the files to upload. This command uploads the complete archive and outer manifest and replaces existing assets with the same names.

```powershell
gh release upload $tag -R FlysoftBeta/tekit --clobber $archive develop/release/out/SHA256SUMS
```

### Gitee

Publish every file in `volumes/` from `master` in `hi-flysoft/study`. The packager uses 90 MiB volumes to fit Gitee's 100 MB attachment limit. This channel keeps the release for the current version.

Set up the CLI on first use.

```powershell
npm install -g @gitee/gitee-cli
gitee auth login
gitee config set default_repo hi-flysoft/study
```

The following cleanup deletes every Gitee release for a different tag in the returned page. Run it only when removal of those releases is explicitly authorized. A successful deletion returns HTTP `204`.

```powershell
$token = gitee auth token
$base = "https://gitee.com/api/v5/repos/hi-flysoft/study/releases"
foreach ($r in (curl.exe -fsS "${base}?per_page=100&access_token=$token" | ConvertFrom-Json)) {
  if ($r.tag_name -ne $tag) {
    curl.exe -fsS -o NUL -w "$($r.tag_name): %{http_code}`n" -X DELETE "$base/$($r.id)?access_token=$token"
  }
}
```

Create the release, look up its ID, and upload the volumes, manifest, and README.

```powershell
gitee release create -R hi-flysoft/study --tag $tag --target master -n $title -b $notes
$id = (gitee release view $tag -R hi-flysoft/study --json=id | ConvertFrom-Json).id
$token = gitee auth token
foreach ($f in Get-ChildItem develop/release/out/volumes -File) {
  curl.exe -fsS --form-string "access_token=$token" -F "file=@$($f.FullName)" `
    "https://gitee.com/api/v5/repos/hi-flysoft/study/releases/$id/attach_files"
}
```

For an authorized replacement, get the existing release ID with `gitee release view` as above. List the attachments, delete each attachment whose filename matches a file you are uploading, and run the upload loop again.

```powershell
gitee api /repos/hi-flysoft/study/releases/$id/attach_files
$attachmentId = Read-Host "Attachment ID"
gitee api "/repos/hi-flysoft/study/releases/$id/attach_files/$attachmentId" -X DELETE
```

<a id="校验并拼接-gitee-分卷"></a>

## Verify and join Gitee volumes

From the directory containing the downloaded volumes, use `sha256sum -c SHA256SUMS` or PowerShell's `Get-FileHash` to verify each volume against the volume manifest. Concatenate the volumes in the order listed in `volumes/README.txt`, then compare the resulting archive's SHA-256 with the complete-archive hash in that README.

For a two-volume archive on Windows, replace the version placeholders with the actual filenames and run the following command.

```powershell
cmd /c copy /b tekit-<productVersion>-110.tar.zst.00+tekit-<productVersion>-110.tar.zst.01 tekit-<productVersion>-110.tar.zst
```

<a id="维护打包契约"></a>

## Maintain the packaging contract

- When changing the APK version asset, metadata, or signing configuration, check the packager's version parsing, single-signer check, and keystore certificate comparison. Reuse the APK and metadata from the same Release build.
- When changing the package layout, preserve the APK and PEM paths, the single `boot/config.example/` directory, runtime path resolution, and extraction checks. Keep the inner checksum manifest and README at the root of `tekit/`.
- The packager coordinates the relative certificate paths in the source and staged trees. Check the VPN build, host example, and host default together when changing the certificate input. [Packager](../../tools/release/package.js)
- Keep the signing keystore, signing properties, MDM SDK properties, and `develop/tmp/` local. Check manifest paths and filenames for each upload. GitHub takes the complete archive and Gitee takes the volumes.
