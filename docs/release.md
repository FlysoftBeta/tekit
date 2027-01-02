# Release

The release is one self-contained package built from this project root. Building is allowed at any
time; uploading and changing the version require an explicit user request.

## Private inputs

Everything below is gitignored and must never be committed. Paths resolve from the project root
(`rootProject.file(...)` in Gradle).

```text
develop/release/
  cert/iflytek.pem            combined PEM: rewriter private key and certificate chain
  keystore/tekit-release.jks  Android signing keystore
  keystore.properties         storeFile, storePassword, keyAlias, keyPassword
  mdm-sdk.properties          appId, appSecret, groupId for the OEM MDM SDK
  out/                        build output; not tracked
```

- `cert/iflytek.pem` is compiled into `BuildConfig.DEFAULT_REWRITER_PEM` for the device rewriter and
  staged into the package as `tekit/cert/iflytek.pem` for the host rewriter. It is a secret because
  it contains the private key, but it is part of the release package by design.
- `keystore.properties` and the keystore sign the APK. `package.js` rejects an APK signed by any
  other key.
- `mdm-sdk.properties` is loaded into `BuildConfig.MDM_SDK_*`; a missing file leaves the fields
  empty.

`develop/tmp/` holds agent notes and test evidence and is also gitignored; it never enters a
release package.

## Build and package

Prerequisites: `JAVA_HOME` at `C:\Program Files\Android\Android Studio\jbr`, Android SDK platform
37.2 and build-tools 37.0.0, NDK 30.0.16248370, Go (`C:\Program Files\Go`), Git on `PATH`, Node.js 20 or newer, and
`local.properties` with `sdk.dir`.

From the project root:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

The script:

1. runs `gradlew.bat :app:assembleRelease` (skip with `--skip-build` to package an existing APK);
2. verifies the APK with build-tools 37.0.0 `apksigner` and confirms its signer certificate matches
   `develop/release/keystore.properties` via `keytool`;
3. regenerates `boot/rewriter/mock.data.js` from `mock/*.json` and checks that the APK embeds the
   rewriter private key;
4. stages `tekit/boot/`, `tekit/cert/iflytek.pem`, `tekit/update/tekit.apk`, `tekit/README.txt` and
   `tekit/SHA256SUMS`, rewriting the example certificate path to the package-local
   `../../cert/iflytek.pem`;
5. writes a candidate archive and Gitee volumes, verifies the extracted package and recombined
   volumes, then promotes the verified set into the output directory.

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

The inner `SHA256SUMS` lists `update/tekit.apk`, `cert/iflytek.pem` and every file under `boot/`; the
outer `SHA256SUMS` hashes the archive. The package carries exactly one `config.example`, at
`boot/config.example/`. The volumes are at most 90 MiB each and have their own `SHA256SUMS`;
`volumes/README.txt` records the concatenation command and the archive SHA-256.

The script never uploads and never reads credentials from the environment.

During promotion, `develop/release/out.previous/` holds the previous output set. Packaging
restores it if promotion fails and removes it after the replacement is in place. If the packager
is forcibly terminated, confirm that the PID recorded in `develop/release/package.lock` has
exited, remove that lock, and rerun packaging. The next run restores the previous output if
`out/` is absent.

## Build and publish

With the version already committed on a clean `v2` branch, one command builds, packages, pushes
and publishes:

```powershell
node tools/release/release.js
```

The command reads the App version from `app/build.gradle.kts`, verifies the packaged files, pushes
`v2` to `origin`, and publishes the GitHub and Gitee releases. It verifies the uploaded asset
names and sizes on both services. Gitee retention runs after the current tag passes verification.

The GitHub CLI (`gh auth login`) and Gitee CLI (`gitee auth login`) must be authenticated. The
command uses their credential stores and reads no tokens from the repository or environment.

- `--skip-build` reuses the existing release APK; `package.js` still verifies and packages it.
- `--overwrite` replaces the GitHub assets and permits replacement of an incomplete Gitee release.
  Publishing a different package over a complete Gitee tag requires a new version.
- `--dry-run` prepares or validates the local package and prints the planned remote actions.

For a first attempt the command runs `package.js`. Before publishing it records the commit, tag,
and archive SHA-256 in `develop/release/publication-attempt.json`. Rerun from the same commit after
an interrupted upload. The command verifies and reuses the recorded package in `out/`. Keep that
directory until both services pass verification. The Gitee release notes carry the archive hash,
which lets a retry distinguish its own partial upload and add the missing assets. The receipt is
removed after both releases verify and Gitee retention completes.

The GitHub and Gitee sections below describe the assets and manual commands for each service.

## Version bump

The App version lives only in `app/build.gradle.kts`. A version change is its own commit, separate from code changes:

- `app/build.gradle.kts`: `versionCode` and `versionName`;

Commit the bump on `v2`; `node tools/release/release.js` builds that commit, pushes it to
`origin v2`, and publishes it.

The manual upload commands below read the version from the App's build file:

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

Repository `hi-flysoft/study`, branch `master`. Gitee rejects attachments above 100 MB, so it gets
the contents of `volumes/` (the parts, `SHA256SUMS` and `README.txt`), never the whole archive.
GitHub releases are kept; Gitee keeps only the current version.

One-time setup:

```powershell
npm install -g @gitee/gitee-cli
gitee auth login
gitee config set default_repo hi-flysoft/study
```

Create the new release and upload every file in `volumes/` while retaining the previous release:

```powershell
$archiveHash = ((Get-Content develop/release/out/SHA256SUMS -Raw).Trim() -split ' +', 2)[0]
$giteeNotes = "$notes`n`nTekit archive SHA-256: $archiveHash"
gitee release create -R hi-flysoft/study --tag $tag --target master -n $title -b $giteeNotes
$id = (gitee release view $tag -R hi-flysoft/study --json=id | ConvertFrom-Json).id
$token = gitee auth token
foreach ($f in Get-ChildItem develop/release/out/volumes) {
  curl.exe -sSf --form-string "access_token=$token" -F "file=@$($f.FullName)" `
    "https://gitee.com/api/v5/repos/hi-flysoft/study/releases/$id/attach_files"
}
```

Verify the new release's attachment names and sizes before pruning other tags:

```powershell
$base = "https://gitee.com/api/v5/repos/hi-flysoft/study/releases"
$attachments = curl.exe -sSf "$base/$id/attach_files?access_token=$token" | ConvertFrom-Json
foreach ($file in Get-ChildItem develop/release/out/volumes -File) {
  $matches = @($attachments | Where-Object { $_.name -eq $file.Name })
  if ($matches.Count -ne 1 -or [long]$matches[0].size -ne $file.Length) {
    throw "Gitee attachment verification failed for $($file.Name)"
  }
}
foreach ($release in (curl.exe -sSf "${base}?per_page=100&access_token=$token" | ConvertFrom-Json)) {
  if ($release.tag_name -ne $tag) {
    curl.exe -sSf -o NUL -X DELETE "$base/$($release.id)?access_token=$token"
  }
}
```

## Reassembling Gitee volumes

`volumes/README.txt` has the exact commands for a POSIX shell and for Windows, and the SHA-256 of the
reassembled archive. In PowerShell use its byte copy, because `cat` is a text alias.

## Rules

- Upload only on an explicit user request; a successful build is not permission to upload.
- Upload only the enumerated assets: whole archive and `SHA256SUMS` on GitHub; the files under
  `volumes/` on Gitee.
- Never upload the keystore, `keystore.properties`, `mdm-sdk.properties` or `develop/tmp/`.
- Prune old Gitee releases after the current Gitee package passes verification. Keep the GitHub
  release history.
- Do not force-push, and do not mix a version bump into a feature commit.
