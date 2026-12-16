# 3. 包安装与卸载

以 system uid（1000）运行的 `tekit-daemon` 持 `INSTALL_PACKAGES`；shell uid（2000）创建 session 时
走 `INSTALL_FROM_ADB`。OEM 框架只在两个条件同时成立时才免确认：

1. 目标包在 `Settings.Global` 的 `install_whitelist` 里（分号包起来：`;a;b;`）；
2. session 的 installer 是它信任的 `com.android.packageinstaller`。

tekit 的两个安装进程：`tekit-adb`（uid 2000）在 bootstrap 中用自己创建的 session 安装主用户的
`app.tekit`；`tekit-daemon`（uid 1000）用 App 通过 bridge 交来的 `IPackageInstaller` 安装主用户的
纳管应用，并在主用户目标下安装自身更新。纳管安装和自更新中，App 把 APK 字节经
可靠管道（`ParcelFileDescriptor.createReliablePipe`）的读端传过来，daemon 不落 APK 文件。
`profile.installSelf` 也由 daemon 执行：它为 managed profile 用户用 App 交来的 `IPackageInstaller`
创建 session，APK 直接取自 App session 的 `sourceDir` 只读描述符，不经过管道。安装与更新的完整流程、状态归属见
[architecture.md](../architecture.md#install-uninstall-self-update-teardown) 与
[bootstrap.md](../bootstrap.md)。

写行和装包是分开的接口：`mdm.rowWrite` / `mdm.rowDelete` 只改目录，`mdm.install` / `mdm.uninstall`
只动主用户里的包；`mdm.install` 要求目录里已有同包、同 `versionCode` 的行，由调用方先写。
`update.install` 是主用户作用域：非主用户目标的 daemon 返回 `PERMISSION_DENIED`；主用户目标下
写自身 row，保留白名单、安装、确认版本并把 row 改成已装版本。主用户安装的前置条件与
`PACKAGE_ADDED` 校验见 3.3。

## 3.1 APK 元数据与签名

写 `APP_INFO` 行要的 `packageName` / `versionCode` / `versionName` / `appSignature` / `md5` 全部从 APK 读。
tekit 里由发起安装的一侧读：

- App 的 `ManagedApps.inspect` 用 `PackageManager.getPackageArchiveInfo` 读用户选中的单个 APK；
  bundle 里的 APK、系统应用下载和自更新包里的 APK 由 `ApkStream` 顺序读一遍得到同样的字段
  （二进制清单；签名取 APK Signing Block 的 v3，否则 v2，否则 v1 PKCS#7 证书；`md5` 与大小）；
- `tekit-adb` 的 `ApkMetadata` 用 shell 的 `PackageManager` 读推送到 `/data/local/tmp` 的 APK；
- `tekit-daemon` 不解析 APK，只接收 `packageName` / `versionCode` 和每个描述符的 `md5` / `size`，
  写 session 时边写边算 `md5`，在装完后用 `IPackageManager` 回读实际版本；实际版本与目标不同时由
  App 再 `mdm.rowWrite` 修正行。

```kotlin
// Android 9 只靠 GET_SIGNATURES 收集归档签名
val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    packageManager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
} else {
    @Suppress("DEPRECATION")
    packageManager.getPackageArchiveInfo(path, flags)
} ?: return null

info.applicationInfo?.apply {          // 读名字/图标前必须先设源目录
    sourceDir = path
    publicSourceDir = path
}
```

| 字段 | 取法 |
| --- | --- |
| `versionCode` | `info.longVersionCode`；App 侧截到 `Int.MAX_VALUE`，`ApkMetadata` 直接 `toInt()` |
| `versionName` | `info.versionName`，空时用 `versionCode.toString()` |
| `appSignature` | `signingInfo.apkContentsSigners.firstOrNull() ?: signingInfo.signingCertificateHistory.firstOrNull() ?: info.signatures?.firstOrNull()`，对 signer DER 取小写 hex MD5 |
| `md5` | base APK 文件的小写 hex MD5 |
| 名称 | `getApplicationLabel(applicationInfo)`（先设上面两个 sourceDir）；安装预览的图标见 3.2 |

坑：**Android 9 只靠 `GET_SIGNATURES` 收集归档签名**，flags 里少了它 `signingInfo` 为 null；
13+ 用 `PackageInfoFlags.of(...)`，SDK < 33 用 int。archive 元数据里的 `applicationInfo` 只有设了
`sourceDir`/`publicSourceDir` 才能读 label/icon。

## 3.2 base 与 split

- `getPackageArchiveInfo` 拒绝 split APK，分片的 `package` / `split` 属性要直接解析二进制
  `AndroidManifest.xml`；没有 `split` 属性的是 base。
- 配置分片名是 `config.<限定符>` 或 `<feature>.config.<限定符>`，限定符为 ABI（`arm64_v8a`）、密度
  （`xhdpi`）或语言（`zh`）。
- 密度分片可能带着图标位图：读归档图标时除了 `sourceDir`，还要设 `splitSourceDirs` /
  `splitPublicSourceDirs`；`PackageManager.loadIcon` 会命中同包名的缓存，所以用
  `getResourcesForApplication` 取图。
- 容器格式和分片选择见[架构](../architecture.md#managed-package-install)。

## 3.3 主用户安装先写应用目录行

`mdm.install` 只装主用户的包，前置条件是目录里已有同包、同 `versionCode` 的行；写行由调用方用
`mdm.rowWrite`（列与写入规则见 [02](02-mdmservice.md)）或应用列表 apply 完成。安装接口自己只做：
加 `install_whitelist`、发 mdmservice refresh、创建并提交 session、回读版本。

主用户的 MDM 在 `PACKAGE_ADDED` 时会按目录校验：没有对应行、或行里的 `versionCode` 与已装版本
不符，包会被静默卸载。所以行里的 `versionCode` / `versionName` / `md5` / `appSignature` 必须是这次要装的那个
APK 的（怎么从 APK 读，见 3.1）。安装顺序（先写行、再装包、版本不同再校正行）见
[architecture.md](../architecture.md#managed-package-install)。`profile.installSelf` 安装
`app.tekit` 自身，不写 `APP_INFO` 行，也不发 mdmservice refresh；它只写全局 `install_whitelist`。

## 3.4 安装白名单

```kotlin
const val INSTALL_WHITELIST_KEY = "install_whitelist"   // Settings.Global，值形如 ";a;b;"
private val lock = Any()                                 // 并发安装会互相覆盖，读改写要串行

fun ensureInstallWhitelisted(pkg: String) = synchronized(lock) {
    val listed = SettingsSecure.getGlobal(INSTALL_WHITELIST_KEY).orEmpty()
        .split(';').filter { it.isNotEmpty() }
    if (pkg in listed) return@synchronized
    SettingsSecure.putGlobal(
        INSTALL_WHITELIST_KEY,
        (listed + pkg).joinToString(";", prefix = ";", postfix = ";"),
    )
}

fun removeInstallWhitelisted(pkgs: Collection<String>) = synchronized(lock) {
    val listed = SettingsSecure.getGlobal(INSTALL_WHITELIST_KEY)?.split(';')?.filter { it.isNotEmpty() }
        ?: return@synchronized
    val remaining = listed.filter { it !in pkgs }
    if (remaining.size == listed.size) return@synchronized
    SettingsSecure.putGlobal(
        INSTALL_WHITELIST_KEY,
        if (remaining.isEmpty()) "" else remaining.joinToString(";", prefix = ";", postfix = ";"),
    )
}
```

`SettingsSecure` 指 [01](01-provider.md) 的 settings provider 封装：daemon 的实现是 `SettingsStore`
（`ListCodec` 读写），bootstrap 的实现是 `ShellSettings`；calling package 随进程：daemon 用
`android`，`tekit-adb` 用 `com.android.shell`。写列表都要串行读改写。

## 3.5 一个 session 装 base + split

`mdm.install` 允许 1–64 个描述符：第一个写 `base.apk`，其余按顺序写 `splitN.apk`；调用方按 base 在
前、split 在后传，`files` 按同样顺序给出每个描述符的 `md5` 与 `size`（`size` 为 0 表示未知，只校验
`md5`），目录行只描述 base。描述符是管道时没有长度：`openWrite` 的长度用 `size`，未知时传 -1。
读完后调 `fd.checkError()`，可靠管道的写端用 `closeWithError` 关闭时这里会抛错；字节数或 `md5`
不符时 `abandon`，不 commit。

```kotlin
// installer：App 通过 bridge 交来的 IPackageInstaller；daemon 不能自己取 package service
const val INSTALL_REPLACE_EXISTING = 0x00000002   // PackageManager 隐藏常量
const val INSTALL_ALLOW_DOWNGRADE = 0x00000080

// Installer 的构造参数含 userId：主用户 0、daemon 目标用户或 profile.installSelf 的 profile 用户；createSession 使用它
// update.install 只在主用户目标下执行；非主用户目标由 handler 直接拒绝
fun installFromFds(
    fds: List<ParcelFileDescriptor>,
    expected: List<ExpectedFile>,           // 每个描述符的 size / md5，顺序与 fds 相同
    metadata: InstallMetadata,
    timeoutMs: Long,
) {
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(metadata.packageName)
        setSize(expected.sumOf { it.size })
    }
    allowReplaceAndDowngrade(params)
    val sessionId = installer.createSession(
        params, Endpoints.PACKAGE_INSTALLER_PACKAGE, userId,
    )
    val raw = installer.openSession(sessionId)
        ?: throw RpcException(ErrorCode.INTERNAL, "install session $sessionId unavailable")
    val session = wrapSession(raw)

    val receiver = LocalIntentReceiver()
    try {
        fds.forEachIndexed { index, fd ->
            val name = if (index == 0) "base.apk" else "split$index.apk"
            val want = expected[index]
            val digest = MessageDigest.getInstance("MD5")
            ParcelFileDescriptor.AutoCloseInputStream(fd.dup()).use { input ->
                session.openWrite(name, 0, want.size.takeIf { it > 0 } ?: -1L).use { out ->
                    val total = DigestInputStream(input, digest).copyTo(out)
                    fd.checkError()             // 管道写端出错时抛 IOException
                    require(want.size == 0L || total == want.size) { "$name size differs" }
                    require(digest.digest().toHex() == want.md5) { "$name md5 differs" }
                    session.fsync(out)          // 不 fsync 时 commit 可能读到缺页
                }
            }
        }
        session.commit(receiver.intentSender())
    } catch (failure: Exception) {
        runCatching { session.abandon() }
        throw failure
    }
    receiver.awaitSuccess(metadata.packageName, timeoutMs)
    confirmInstalled(metadata.packageName, metadata.versionCode)   // commit 成功 ≠ 已生效
}

/** 让同版本覆盖写、回滚版本也能装。 */
fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
    runCatching {
        val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
        field.setInt(params, field.getInt(params) or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE)
    }   // 失败也继续：真正被拒会在 commit 回执里体现
}
```

`openSession` 返回的是 `IPackageInstallerSession` binder。必须套进公开的 `PackageInstaller.Session`
（隐藏构造），这样 `openWrite` 才按当前系统版本的写协议走（API 28 是 FileBridge）。

```kotlin
fun wrapSession(raw: IPackageInstallerSession): PackageInstaller.Session {
    val constructor = PackageInstaller.Session::class.java
        .getDeclaredConstructor(IPackageInstallerSession::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(raw) as PackageInstaller.Session
}
```

（“provided-fd 的 `write`”是 reverse 模式，只有 shell uid 能用，system uid 只能流式写。）

版本回读：

```kotlin
fun confirmInstalled(pkg: String, expected: Int) {
    val deadline = System.currentTimeMillis() + 15_000
    while (true) {
        val installed = runCatching { versionCode(pkg) }.getOrDefault(-1)
        if (installed >= expected) return
        if (System.currentTimeMillis() >= deadline) {
            throw RpcException(ErrorCode.INTERNAL, "installed $pkg but PackageManager reports $installed")
        }
        Thread.sleep(500)
    }
}
```

## 3.6 接收 commit 回执（没有 ProcessRecord 也能收）

以 system uid 跑在 `app_process` 里的进程不是注册在 ActivityManager 中的 App，收不到广播；自建一个
`IIntentSender.Stub`，`send` 的参数表必须是设备上的 API 28 形状。

```kotlin
class LocalIntentReceiver {
    private val results = SynchronousQueue<Intent>()

    private val sender = object : IIntentSender.Stub() {
        override fun send(
            code: Int, intent: Intent?, resolvedType: String?,
            whitelistToken: IBinder?, finishedReceiver: IIntentReceiver?,
            requiredPermission: String?, options: Bundle?,
        ) {
            results.offer(intent ?: Intent(), 5, TimeUnit.SECONDS)
        }
    }

    fun intentSender(): IntentSender {
        val constructor = IntentSender::class.java.getDeclaredConstructor(IIntentSender::class.java)
        constructor.isAccessible = true
        return constructor.newInstance(sender) as IntentSender
    }

    fun awaitSuccess(pkg: String, timeoutMs: Long) {
        val intent = results.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: throw RpcException(ErrorCode.TIMEOUT, "installing $pkg did not report a result")
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "silent install of $pkg needs user action; check install_whitelist and the installer",
            )
            else -> throw RpcException(
                ErrorCode.INTERNAL,
                "refused $pkg (status $status): ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
            )
        }
    }
}
```

## 3.7 卸载

```kotlin
const val DELETE_SUCCEEDED = 1

fun uninstall(pkg: String, userId: Int) {
    val code = AtomicInteger(Int.MIN_VALUE)
    val latch = CountDownLatch(1)
    val observer = object : IPackageDeleteObserver2.Stub() {
        override fun onUserActionRequired(intent: Intent) {
            code.compareAndSet(Int.MIN_VALUE, Int.MIN_VALUE + 1); latch.countDown()
        }
        override fun onPackageDeleted(name: String?, returnCode: Int, message: String?) {
            code.set(returnCode); latch.countDown()
        }
    }
    packageManager().deletePackageVersioned(
        VersionedPackage(pkg, PackageManager.VERSION_CODE_HIGHEST), observer, userId, 0,
    )
    if (!latch.await(60, TimeUnit.SECONDS)) throw RpcException(ErrorCode.TIMEOUT, "uninstall $pkg timed out")
    when (code.get()) {
        DELETE_SUCCEEDED -> Unit
        Int.MIN_VALUE + 1 -> throw RpcException(ErrorCode.PERMISSION_DENIED, "user confirmation required")
        else -> throw RpcException(ErrorCode.INTERNAL, "PackageManager refused ($code)")
    }
}
```

tekit 的 daemon 先用 `getPackageInfo` 判断是否已安装：不存在就是成功；`onPackageDeleted` 返回
`DELETE_FAILED_INTERNAL_ERROR` 时再检查一次，此时不存在也算成功。`app.tekit` 不走这条路径：
自身更新和 teardown 有自己的安装/卸载流程。

## 3.8 谁在装：身份与 session 归属

Binder 只把**当前调用进程**的 uid 带给服务端，不会保留“最初拿到 binder 的进程”。
`Binder.getCallingUid()` 的语义就是“发送当前事务的进程的 uid”（[Binder.java](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/os/Binder.java)）。
所以把 `IPackageInstaller` 交给 uid 1000 的 daemon 后，服务端取到的 `callingUid` 就是 1000，不是 App。

`PackageInstallerService.createSessionInternal`（[源码](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/services/core/java/com/android/server/pm/PackageInstallerService.java)）：

```java
final int callingUid = Binder.getCallingUid();
if (callingUid == Process.SHELL_UID || callingUid == Process.ROOT_UID) {
    params.installFlags |= PackageManager.INSTALL_FROM_ADB;
} else {
    if (mContext.checkCallingOrSelfPermission(INSTALL_PACKAGES) != GRANTED) {
        mAppOps.checkPackage(callingUid, installerPackageName);
    }
}
...
new PackageInstallerSession(..., installerPackageName, callingUid, ...);
```

- session 的 `installerUid` 就是创建者 uid；
- `openSession` / `openWrite` / `commit` 都检查 `callingUid == ROOT || callingUid == mInstallerUid`，否则 `SecurityException`
  （`PackageInstallerSession.assertCallerIsOwnerOrRootLocked`）。

→ **App 只能把 `IPackageManager` / `IPackageInstaller` 服务句柄交出去；session 必须由真正执行安装的进程自己建、自己写、自己 commit。**
把 App 建好的 session 转手没有用。

- `tekit-adb` 是 uid 2000：它创建的 session 归 shell uid，`INSTALL_FROM_ADB` 分支生效；这是 bootstrap
  安装 `app.tekit` 的路径。
- `tekit-daemon` 是 uid 1000：`Context.checkCallingOrSelfPermission` 最终走
  `ActivityManager.checkComponentPermission`，AOSP 9 对 `uid == 0 || uid == SYSTEM_UID` 直接返回
  `PERMISSION_GRANTED`（[ActivityManager.java](http://androidxref.com/9.0.0_r3/xref/frameworks/base/core/java/android/app/ActivityManager.java#2254)）。
  因此 `createSession` 的 `INSTALL_PACKAGES` 检查直接通过、`mAppOps.checkPackage` 被跳过（installer 可以写
  `com.android.packageinstaller`），后续 `isInstallerSystem` 也免掉权限确认；`DELETE_PACKAGES`、
  `WRITE_SECURE_SETTINGS` 这类走 `Context` 的检查同理。
- `profile.installSelf` 的 session 同样由 daemon 创建，`userId` 是请求里的 profile 用户；
  `install_whitelist` 和 installer 名称不变，版本回读用该用户的 PackageManager。

例外：设备改掉 system-uid 特判或进程被降权时，会退回 `checkPackage(1000, installer)` 而失败；以
`logcat` / `dmesg` 为准。

## 3.9 bootstrap 安装后的 App 启动

`tekit-adb` 用 `am start -W -n app.tekit/.SettingsActivity`（有 appConfig 时再带
`--es app.tekit.installer.APP_CONFIG <base64>`）启动 App。App 启动失败只记录日志，不回滚安装。
主用户里 App 进程的角色是 `COMPANION`，`SettingsActivity` 直接 finish，不应用 appConfig；启动
`tekit-daemon` 不属于 bootstrap，手动启动入口在 Primary 的 Status 页，而 managed profile 的
bootstrap 及其 Primary 路径尚未实现。
