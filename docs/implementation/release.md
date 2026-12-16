# release

Implementation contract for building, signing, packaging and uploading a tekit release: private
inputs, the package script, the artifacts, the version bump and the GitHub/Gitee commands. Module
toolchain and test commands are in [build.md](build.md); the host suite's own reference is
[boot/README.md](../../boot/README.md).

Code: [`tools/release/package.js`](../../tools/release/package.js),
[`app/build.gradle.kts`](../../app/build.gradle.kts),
[`daemon/build.gradle.kts`](../../daemon/build.gradle.kts),
[`vpn/build.gradle.kts`](../../vpn/build.gradle.kts),
[`boot/package.json`](../../boot/package.json).

## Private inputs

These paths are gitignored and are never committed. Paths resolve from the project root
(`rootProject.file(...)` in Gradle).

```text
develop/release/
  cert/iflytek.pem            combined PEM: rewriter private key and certificate chain
  keystore/tekit-release.jks  Android signing keystore
  keystore.properties         storeFile, storePassword, keyAlias, keyPassword
  mdm-sdk.properties          appId, appSecret, groupId for the OEM MDM SDK
  out/                        build output; not tracked
```

- `cert/iflytek.pem` is compiled into `BuildConfig.DEFAULT_REWRITER_PEM` in `:vpn` for the device
  rewriter and is staged into the package as `tekit/cert/iflytek.pem` for the host rewriter. It
  contains a private key and is part of the release package by design.
- `keystore.properties` and the keystore sign the APK. `package.js` rejects an APK signed by any other
  key.
- `mdm-sdk.properties` loads into `BuildConfig.MDM_SDK_*`; a missing file leaves the fields empty.
- `develop/tmp/` is gitignored and never enters a release package.

## Build and package

Prerequisites: `JAVA_HOME` at `C:\Program Files\Android\Android Studio\jbr`, Android SDK platform
37.2 and build-tools 37.0.0, NDK 30.0.16248370, Go (`C:\Program Files\Go`), Node.js 20 or newer, and
`local.properties` with `sdk.dir`.

From the project root:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

`--skip-build` packages an existing release APK without running Gradle. The script:

1. runs `gradlew.bat :app:assembleRelease` (unless `--skip-build`);
2. reads `app/build/outputs/apk/release/output-metadata.json`, verifies the APK with build-tools
   37.0.0 `apksigner`, requires exactly one signer, and compares its certificate SHA-256 with the
   `keytool` fingerprint of the configured keystore alias;
3. regenerates `boot/rewriter/mock.data.js` from `mock/*.json` and checks that the release APK's
   dex contains the rewriter private-key block;
4. stages `tekit/boot/` (installer, rewriter, scripts, `package.json`, `config.example`), the APK as
   `tekit/update/tekit.apk`, the combined PEM as `tekit/cert/iflytek.pem`, `tekit/README.txt` and
   `tekit/SHA256SUMS`, rewriting the example certificate path to the package-local
   `../../cert/iflytek.pem`;
5. verifies the staged installer resolves `update/tekit.apk`, the staged rewriter config resolves
   `cert/iflytek.pem`, no staged file references `develop/tmp`, and exactly one `config.example`
   exists under `boot/`;
6. writes the archive `tekit-<versionName>-<versionCode>.tar.zst`, writes the outer `SHA256SUMS`,
   extracts and verifies the archive, and splits it into Gitee volumes.

The script never uploads and never reads credentials from the environment.

Output under `develop/release/out/`:

```text
tekit-<versionName>-<versionCode>.tar.zst
SHA256SUMS
volumes/
  tekit-<versionName>-<versionCode>.tar.zst.00
  tekit-<versionName>-<versionCode>.tar.zst.01
  SHA256SUMS
  README.txt
```

The archive root is `tekit/`:

```text
tekit/
  boot/                 installer/, rewriter/, scripts/, package.json, config.example/
  cert/iflytek.pem      combined PEM (private key and chain) for both rewriters
  update/tekit.apk      signed release APK
  README.txt
  SHA256SUMS
```

The inner `SHA256SUMS` lists `update/tekit.apk`, `cert/iflytek.pem` and every file under `boot/` in
`sha256  path` form. The outer `SHA256SUMS` hashes the archive. The staged `boot/` excludes tests,
`node_modules`, a local `boot/config/`, and build/coverage directories; the staged
`boot/rewriter/package.json` is omitted and the staged `boot/config.example/rewriter.json` plus
`boot/rewriter/config.js` point at `../../cert/iflytek.pem`. Each volume is at most 90 MiB;
`volumes/SHA256SUMS` hashes the parts and `volumes/README.txt` records the concatenation commands and
the archive SHA-256.

The archive name uses `versionName` and `versionCode` from the APK metadata; a `versionName`
containing any of `\ / : * ? " < > |` fails packaging.

## Version bump

The version lives in two files. A version change is its own commit, separate from code changes:

- `app/build.gradle.kts`: `versionCode` and `versionName`;
- `daemon/build.gradle.kts`: `buildConfigField("int", "VERSION_CODE", ...)` and
  `buildConfigField("String", "VERSION_NAME", ...)`.

The daemon reports its compiled `VERSION_CODE` in `system.hello`/`system.status`; the App handshake
compares it with its own build. Build again after the bump, then commit, then push to `origin v2`
before creating a release.

The upload commands below read the version from the App's build file:

```powershell
$gradle = Get-Content app/build.gradle.kts -Raw
$name = [regex]::Match($gradle, 'versionName = "([^"]+)"').Groups[1].Value
$code = [regex]::Match($gradle, 'versionCode = (\d+)').Groups[1].Value
$tag = "tekit-$name"
$title = "tekit $name"
$notes = "tekit $name (versionCode $code)"
$archive = "develop/release/out/tekit-$name-$code.tar.zst"
```

## GitHub

Repository `FlysoftBeta/tekit`, target `v2`. GitHub carries the whole archive and the outer
`SHA256SUMS`.

```powershell
git push origin v2
gh release create $tag -R FlysoftBeta/tekit --target v2 --title $title --notes $notes `
  $archive develop/release/out/SHA256SUMS
```

Overwrite an existing release only when the user asks:
`gh release upload $tag -R FlysoftBeta/tekit --clobber <assets...>`.

## Gitee

Repository `hi-flysoft/study`, branch `master`. Gitee rejects attachments above 100 MB, so it receives
the contents of `volumes/` (the parts, `SHA256SUMS` and `README.txt`), never the whole archive.
GitHub releases are kept; Gitee keeps only the current version.

One-time setup:

```powershell
npm install -g @gitee/gitee-cli
gitee auth login
gitee config set default_repo hi-flysoft/study
```

Before creating a release, delete every Gitee release whose tag is not the current one. This is the
normal release step; do not skip it and do not ask per release:

```powershell
$token = gitee auth token
$base = "https://gitee.com/api/v5/repos/hi-flysoft/study/releases"
foreach ($r in (curl.exe -sS "${base}?per_page=100&access_token=$token" | ConvertFrom-Json)) {
  if ($r.tag_name -ne $tag) {
    curl.exe -sS -o NUL -w "$($r.tag_name): %{http_code}`n" -X DELETE "$base/$($r.id)?access_token=$token"
  }
}
```

Then create the release and upload every file in `volumes/`:

```powershell
gitee release create -R hi-flysoft/study --tag $tag --target master -n $title -b $notes
$id = (gitee release view $tag -R hi-flysoft/study --json=id | ConvertFrom-Json).id
$token = gitee auth token
foreach ($f in Get-ChildItem develop/release/out/volumes) {
  curl.exe -sSf --form-string "access_token=$token" -F "file=@$($f.FullName)" `
    "https://gitee.com/api/v5/repos/hi-flysoft/study/releases/$id/attach_files"
}
```

A deletion returns 204. When retrying, first delete same-name attachments of the current release:

```powershell
gitee api /repos/hi-flysoft/study/releases/$id/attach_files
gitee api /repos/hi-flysoft/study/releases/$id/attach_files/<attachment-id> -X DELETE
```

## Reassembling Gitee volumes

`volumes/README.txt` has the exact commands for a POSIX shell and for Windows and the SHA-256 of the
reassembled archive. In PowerShell use its byte copy, because `cat` is a text alias:

```powershell
cmd /c copy /b tekit-<name>-<code>.tar.zst.00+tekit-<name>-<code>.tar.zst.01 tekit-<name>-<code>.tar.zst
```

Verify each part with `sha256sum -c SHA256SUMS` (or `Get-FileHash`), then compare the reassembled
archive with the hash in `volumes/README.txt`.

## Rules

- Upload only on an explicit user request; a successful build is not permission to upload. Building
  does not change the version, create a GitHub/Gitee release or upload assets.
- Upload only the enumerated assets: the whole archive and `SHA256SUMS` on GitHub; the files under
  `volumes/` on Gitee.
- Never upload the keystore, `keystore.properties`, `mdm-sdk.properties` or `develop/tmp/`.
- Delete Gitee releases whose tag is not the current one as part of every release; never delete
  GitHub releases.
- Do not force-push, and do not mix a version bump into a feature commit.
- The package README and `SHA256SUMS` are generated artifacts; do not edit the staged package by
  hand and expect later runs to retain the change.

## Upgrade notes

- The version bump touches both version sources; the App's `DaemonVersionCheck` compares the compiled
  daemon code with the App code. A release with only one bumped source produces a handshake mismatch.
- `package.js` rejects a release APK without the private rewriter key in its dex, a signer that does
  not match `keystore.properties`, an archive without the required entries, a duplicate
  `config.example`, and any staged reference to `develop/tmp`. A packaging change must keep those
  checks.
- The Gitee split is 90 MiB per volume and the naming is `*.tar.zst.<NN>`. The archive and volume
  names use the App's version fields; the inner checksum file and README stay in the package root.
- The host rewriter config's certificate path is source-tree relative in the source and package
  relative in the package. The script rewrites and proves both; do not commit a package-local path
  into `boot/config.example/rewriter.json`.
- `develop/release/cert/iflytek.pem` is both the device rewriter's compiled certificate and the host
  rewriter's listener certificate. The release must ship the same PEM once at the package root.
- The script writes `develop/release/out/tekit-*.tar.zst`, the outer checksum and the volumes and
  cleans matching prior outputs; unrelated files in `out/` are left. `--skip-build` requires an
  existing release APK and metadata.
- The GitHub and Gitee commands are operator steps; the script never reads credentials and never
  uploads. A Gitee release deletion list is part of the normal release procedure.

## Code paths

| Path | Role |
| --- | --- |
| `tools/release/package.js` | Build, signature checks, staging, checksums, archive, volumes |
| `app/build.gradle.kts` | App version and signing/keystore configuration |
| `daemon/build.gradle.kts` | Daemon compiled version fields |
| `vpn/build.gradle.kts` | Rewriter PEM compiled into the VPN module |
| `boot/config.example/*`, `boot/rewriter/config.js` | Source and staged host config |
| `boot/scripts/build-mocks.js` | Mock body generation for the host suite |
| `develop/release/out/` | Generated archive, checksums and volumes (not tracked) |
