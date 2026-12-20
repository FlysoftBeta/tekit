# 发布

本页给出组合发布包的私有输入、构建命令、产物和分发步骤。编译和测试任务见[编译与测试](build.md)，主机端配置与运行见 [boot/README.md](../../boot/README.md)。

## 签名与私有构建输入

下列路径以项目根目录为基准，文件由本地构建环境提供。

| 路径 | 内容和用途 |
| --- | --- |
| `develop/release/keystore.properties` | Java properties 文件，包含 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`。Gradle 与打包脚本均相对项目根目录解析 `storeFile`。 |
| `develop/release/keystore/tekit-release.jks` | 项目的 Android Release 签名库。实际路径由 `storeFile` 指定。 |
| `develop/release/mdm-sdk.properties` | Java properties 文件，包含 OEM MDM SDK 的 `appId`、`appSecret` 和 `groupId`。对应的 `BuildConfig.MDM_SDK_*` 在属性缺省时为空字符串。 |
| `develop/release/cert/iflytek.pem` | 包含私钥与证书链的 Rewriter PEM。`:vpn` 将其编译到 `BuildConfig.DEFAULT_REWRITER_PEM`，组合包将同一输入复制到 `tekit/cert/iflytek.pem`。 |

签名和 SDK 属性由 [app/build.gradle.kts](../../app/build.gradle.kts) 读取，Rewriter PEM 由 [vpn/build.gradle.kts](../../vpn/build.gradle.kts) 读取。私有输入、`develop/tmp/` 和输出目录均在版本控制之外。

`keystore.properties` 使用以下字段。将尖括号中的占位值换成签名库对应的值。使用正斜杠书写路径，打包脚本按行读取 `key=value`。

```properties
storeFile=develop/release/keystore/tekit-release.jks
storePassword=<store-password>
keyAlias=<key-alias>
keyPassword=<key-password>
```

`mdm-sdk.properties` 由 OEM MDM SDK 的配置填充。

```properties
appId=<app-id>
appSecret=<app-secret>
groupId=<group-id>
```

## Build and package

准备[构建环境](build.md#配置构建环境)和上述私有输入。打包需要 Windows 上的 Node.js 20 或更新版本、可用的 JDK、包含 `apksigner.bat` 的 Android Build Tools 37.0.0，以及支持 zstd 的 `tar`。脚本优先使用系统的 `tar.exe`，也可从 `PATH` 解析 `tar`。

在项目根目录构建并验证完整组合包。

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

已有签名 Release APK 和对应的 `output-metadata.json` 时，可复用该构建。签名验证、暂存和归档校验照常执行。

```powershell
node tools/release/package.js --skip-build
```

[tools/release/package.js](../../tools/release/package.js) 依次执行以下工作。

1. 默认运行 `gradlew.bat :app:assembleRelease`，读取 `app/build/outputs/apk/release/output-metadata.json` 中的 APK 文件名、应用 ID 和版本。归档名取自这个 APK 的 `versionName` 和 `versionCode`。文件名字段 `versionName` 不能包含 `\ / : * ? " < > |`。
2. 使用 `apksigner` 校验 APK，要求恰好一个签名者。用 `keytool` 读取配置的签名库别名，核对签名者证书的 SHA-256 指纹。
3. 调用 [boot/scripts/build-mocks.js](../../boot/scripts/build-mocks.js) 更新主机 rewriter 的内置响应数据，并检查 Release APK 的 DEX 中含有 PEM 私钥块的标记。
4. 暂存 APK、主机组件和 PEM。将暂存的 [boot/config.example/rewriter.json](../../boot/config.example/rewriter.json) 和 [boot/rewriter/config.js](../../boot/rewriter/config.js) 中的证书路径切换到包内的 `../../cert/iflytek.pem`。脚本用暂存代码核对 installer 默认解析到 `update/tekit.apk`，rewriter 的示例配置与默认路径都解析到 `cert/iflytek.pem`，并拒绝暂存树中指向 `develop/tmp` 的引用。
5. 写入包内校验清单和说明，创建归档，检查必需条目及唯一的 `boot/config.example/`。解压归档并验证包内清单，随后生成归档 SHA-256 和 Gitee 分卷及其校验清单。

脚本的操作范围是本地构建和打包。上传由[分发](#分发)命令执行。脚本从本地属性文件读取签名凭据，`JAVA_HOME` 和 Android SDK 等环境变量用于解析工具路径。

## 检查产物

打包输出位于 `develop/release/out/`。

```text
tekit-<versionName>-<versionCode>.tar.zst
SHA256SUMS
volumes/
  tekit-<versionName>-<versionCode>.tar.zst.00
  tekit-<versionName>-<versionCode>.tar.zst.01
  ...
  SHA256SUMS
  README.txt
```

归档的根目录为 `tekit/`。

```text
tekit/
  boot/                 installer/、rewriter/、scripts/、package.json、config.example/、README.md
  cert/iflytek.pem      主机 Rewriter PEM
  update/tekit.apk      已签名的 Release APK
  README.txt           使用命令、APK 与签名证书的 SHA-256
  SHA256SUMS
```

包内 `SHA256SUMS` 为 `update/tekit.apk`、`cert/iflytek.pem` 和 `boot/` 下的每个文件写入 `sha256  path`。外层 `SHA256SUMS` 校验完整归档。分卷按 `.00`、`.01` 等编号，每卷最多 90 MiB，`volumes/SHA256SUMS` 校验各卷，`volumes/README.txt` 记录拼接命令和完整归档的哈希。

暂存的 `boot/` 只复制运行所用的目录、示例和说明，排除 `test/`、`node_modules/`、本地 `config/`、构建与覆盖率目录，以及 `boot/rewriter/package.json`。包内证书路径适用于暂存树，源树的配置和默认值指向项目中的私有输入。

每次打包重建暂存目录、解包验证目录和 `volumes/`。输出目录中的匹配产物（`tekit*.zip`、`tekit*.apk`、`tekit*.tar.zst` 和数字后缀的同名分卷）会清理，外层 `SHA256SUMS` 会重新生成。要调整包内说明、模板或校验范围，请修改其生成逻辑或源文件。

<a id="同步版本与准备发布"></a>

## Prepare a release

For an authorized version change, update `tekitCode` and `tekitName` in the [Gradle version catalog](../../gradle/libs.versions.toml) together in a dedicated `version:` commit. The [App](../../app/build.gradle.kts) and [Daemon](../../daemon/build.gradle.kts) compile the same release identity into their own build constants. An already running Daemon reports the version of the APK it started from. The App requires a matching version code during the handshake.

After [building and packaging](#build-and-package), run the following from the project root to derive release variables from the same APK metadata as the packager. Verify that the archive matches the build before an authorized upload.

```powershell
$metadata = Get-Content -Raw app/build/outputs/apk/release/output-metadata.json | ConvertFrom-Json
$name = $metadata.elements[0].versionName
$code = $metadata.elements[0].versionCode
$tag = "tekit-$name"
$title = "tekit $name"
$notes = "tekit $name (versionCode $code)"
$archive = "develop/release/out/tekit-$name-$code.tar.zst"
```

## 分发

收到明确的发布或上传请求后执行。覆盖已有 release 需明确授权。

### GitHub

向 `FlysoftBeta/tekit` 的 `v2` 发布完整归档与外层 `SHA256SUMS`。GitHub 保留各版本的 release。

```powershell
git push origin v2
gh release create $tag -R FlysoftBeta/tekit --target v2 --title $title --notes $notes `
  $archive develop/release/out/SHA256SUMS
```

获得覆盖授权后，传入本次需要覆盖的资产。以下命令上传完整归档与外层清单，并替换已有的同名资产。

```powershell
gh release upload $tag -R FlysoftBeta/tekit --clobber $archive develop/release/out/SHA256SUMS
```

### Gitee

向 `hi-flysoft/study` 的 `master` 发布 `volumes/` 中的所有文件。每个附件的上限为 100 MB，分卷大小为 90 MiB。Gitee 只保留当前版本的 release。

首次配置命令行工具时运行。

```powershell
npm install -g @gitee/gitee-cli
gitee auth login
gitee config set default_repo hi-flysoft/study
```

创建 release 前清理其他 tag 对应的 Gitee release。删除成功的 HTTP 状态码为 `204`。

```powershell
$token = gitee auth token
$base = "https://gitee.com/api/v5/repos/hi-flysoft/study/releases"
foreach ($r in (curl.exe -fsS "${base}?per_page=100&access_token=$token" | ConvertFrom-Json)) {
  if ($r.tag_name -ne $tag) {
    curl.exe -fsS -o NUL -w "$($r.tag_name): %{http_code}`n" -X DELETE "$base/$($r.id)?access_token=$token"
  }
}
```

创建当前 release、查询其 ID 并上传分卷及其清单和说明。

```powershell
gitee release create -R hi-flysoft/study --tag $tag --target master -n $title -b $notes
$id = (gitee release view $tag -R hi-flysoft/study --json=id | ConvertFrom-Json).id
$token = gitee auth token
foreach ($f in Get-ChildItem develop/release/out/volumes -File) {
  curl.exe -fsS --form-string "access_token=$token" -F "file=@$($f.FullName)" `
    "https://gitee.com/api/v5/repos/hi-flysoft/study/releases/$id/attach_files"
}
```

获得覆盖授权后重试已有 release 时，用 `gitee release view` 获取已有 release 的 ID，先列出附件，再将与本次上传文件同名的附件按 ID 删除。完成后运行上传循环。

```powershell
gitee api /repos/hi-flysoft/study/releases/$id/attach_files
$attachmentId = Read-Host "Attachment ID"
gitee api "/repos/hi-flysoft/study/releases/$id/attach_files/$attachmentId" -X DELETE
```

## 校验并拼接 Gitee 分卷

先用 `sha256sum -c SHA256SUMS` 或 PowerShell 的 `Get-FileHash` 核对每个分卷。按 `volumes/README.txt` 中列出的文件名顺序执行字节拼接，然后用该文件记载的完整归档 SHA-256 核对产物。

当产物恰有两卷时，Windows 拼接命令的形状如下。将示例中的版本占位符换成实际名称。

```powershell
cmd /c copy /b tekit-<name>-<code>.tar.zst.00+tekit-<name>-<code>.tar.zst.01 tekit-<name>-<code>.tar.zst
```

## 维护打包契约

- 修改 APK 元数据或签名配置时，核对打包脚本的版本解析、单签名者校验和签名库证书比对。复用编译产物时，APK 和元数据应来自同一次 Release 构建。
- 调整包布局时，保持 APK 与 PEM 的稳定路径、单个 `boot/config.example/`、运行时路径解析和归档解包验证。包内校验清单和说明存放在 `tekit/`。
- 源树和包内各自的证书相对路径由 [tools/release/package.js](../../tools/release/package.js) 协调。调整证书输入时同步核对 VPN 构建配置、主机示例和主机默认值。
- 签名库、签名属性、MDM SDK 属性和 `develop/tmp/` 均留在本地。分发渠道分别使用完整归档与分卷，上传前核对清单与文件名。
