# 3. 包安装与卸载

Android 的公开 `PackageInstaller` 接口为 APK 创建安装会话。调用者写入 APK 后通过
`Session.commit(IntentSender)` 提交，系统异步返回 `EXTRA_STATUS`。提交返回表示系统收到请求。
`STATUS_PENDING_USER_ACTION` 表示系统要求用户操作，普通安装可使用回执 `Intent.EXTRA_INTENT`
中的系统界面继续。`STATUS_SUCCESS` 表示安装成功。`STATUS_FAILURE_ABORTED` 表示操作中止，
`STATUS_FAILURE_BLOCKED` 表示安装被系统或策略阻止。失败回执可用 `EXTRA_STATUS_MESSAGE` 取得说明。
[Android PackageInstaller 状态](https://developer.android.com/reference/android/content/pm/PackageInstaller#STATUS_PENDING_USER_ACTION)

On [AOSP Android 9](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/PackageInstallerService.java#L801-L847), the pending user action carries `PackageInstaller.EXTRA_SESSION_ID` and `Intent.EXTRA_INTENT`. The terminal callback also has an `EXTRA_PACKAGE_NAME` field for the base package. [`PackageInfo.splitNames`](https://developer.android.com/reference/android/content/pm/PackageInfo#splitNames) lists the installed split APK names. These are the manifest split names, independent of the filenames used to write a session.

公开安装会话作用于调用者所在的 Android 用户。系统按用户记录软件包的安装状态，并可在设备上的多个用户之间共享同包名应用的代码和版本。用当前用户的 `PackageManager` 读取本用户的安装状态。

### 工作资料的安装策略

From API 29, [`DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY`](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY) applies the unknown-source restriction across all users and profiles. The per-user restriction and the device-wide restriction have distinct keys.

[`DISALLOW_INSTALL_APPS`](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_APPS) 限制用户安装应用。[`DISALLOW_INSTALL_UNKNOWN_SOURCES`](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_UNKNOWN_SOURCES) 限制用户启用未知来源安装。[Android 9 的设备策略服务](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L2158-L2173) 为新工作资料的 Profile Owner 记录后一项默认限制。

[`DevicePolicyManager.getUserRestrictions(admin)`](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#getUserRestrictions(android.content.ComponentName)) 返回该管理员设置的限制。管理员通过 `addUserRestriction(admin, key)` 和 `clearUserRestriction(admin, key)` 管理自己的限制。[用户当前生效的限制](https://developer.android.com/reference/android/os/UserManager#hasUserRestriction(java.lang.String)) 还包括系统和其他管理员设置的限制。[`PackageManager.canRequestPackageInstalls()`](https://developer.android.com/reference/android/content/pm/PackageManager#canRequestPackageInstalls()) 表示当前调用包是否获准作为安装来源。

Android Enterprise 为具备相应管理身份的安装器提供免交互能力。全托管设备上的 Device Owner 在
Android 6.0（API 23）起受支持。全托管设备上已关联的次用户或工作资料的 Profile Owner 在 Android 9
（API 28）起受支持。普通工作资料的 Profile Owner 身份本身不满足 affiliated profile owner 条件。
[Android Enterprise 应用安装](https://developer.android.com/work/dpc/dedicated-devices/cookbook#install_app_packages)

OEM 兼容接口涉及 `Settings.Global.install_whitelist` 和会话的安装器包名
`com.android.packageinstaller`。字段格式见 §3.4，身份和会话归属见 §3.8。设备是否要求用户确认，
以 `PackageInstaller` 的状态回执为准。

## 3.1 APK 元数据与签名

`getPackageArchiveInfo` 接收 APK 路径和查询 flags，返回 `PackageInfo` 或 `null`。可用返回值和
归档文件填充 `APP_INFO` 的包名、版本和摘要字段。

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
| `packageName` | `info.packageName` |
| `versionCode` | `info.longVersionCode`，目录和示例的会话元数据以 `Int` 传递 |
| `versionName` | `info.versionName`，空白时用 `versionCode.toString()` |
| `appSignature` | 有 `signingInfo` 时先取 `apkContentsSigners` 首项，再取 `signingCertificateHistory` 首项。无 `signingInfo` 时取 `info.signatures` 首项。对证书 DER 取小写十六进制 MD5 |
| `md5` | base APK 文件的小写 hex MD5 |
| 名称 | `getApplicationLabel(applicationInfo)`（先设上面两个 sourceDir） |

Android 9 查询归档签名时需带 `GET_SIGNATURES`，只传 `GET_SIGNING_CERTIFICATES` 时归档可能返回空
`signingInfo`。API 33 起可传 `PackageInfoFlags`，API 32 及以下传 `Int`。读取归档名称或图标前，
给 `applicationInfo.sourceDir` 和 `publicSourceDir` 设置 APK 路径。

## 3.2 base 与 split

- `getPackageArchiveInfo` 读取 base APK。识别 split APK 时读取二进制 `AndroidManifest.xml` 的
  `package` 和 `split` 属性。无 `split` 属性的归档为 base。
- 配置分片名是 `config.<限定符>` 或 `<feature>.config.<限定符>`，限定符为 ABI（`arm64_v8a`）、密度
  （`xhdpi`）或语言（`zh`）。
- 密度分片可能带着图标位图：读归档图标时除了 `sourceDir`，还要设 `splitSourceDirs` /
  `splitPublicSourceDirs`；`PackageManager.loadIcon` 会命中同包名的缓存，所以用
  `getResourcesForApplication` 取图。

## 3.3 MDM 对已安装包的目录校验

OEM 主用户的 MDM 可在 `PACKAGE_ADDED` 后按应用目录核对包名和 `versionCode`。缺少目录行或版本
不匹配时，MDM 可能卸载该包。目录的 `versionCode` / `versionName` / `md5` / `appSignature` 应描述
实际安装的 APK。会话回执与 MDM 后续处理是两个结果，目标用户中的包查询反映当前安装状态。

## 3.4 安装白名单

`install_whitelist` 是 OEM 在 `Settings.Global` 中使用的键，值为 `;a;b;` 形式的包名列表，
空串表示空列表。Global 由设备上的用户共享，`_user` 是 Provider 调用的目标用户参数。
写入由 Settings Provider 检查调用身份和 `WRITE_SECURE_SETTINGS` 等相应权限。Profile Owner
身份本身不授予对该键的任意写权限。
[Settings.Global](https://developer.android.com/reference/android/provider/Settings.Global)
[WRITE_SECURE_SETTINGS](https://developer.android.com/reference/android/Manifest.permission#WRITE_SECURE_SETTINGS)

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

`SettingsSecure` 指 [外部 ContentProvider](01-provider.md) 中封装的 `GET_global` / `PUT_global` 调用。
同一锁只串行化使用该锁的读、改、写。Settings Provider 没有给该列表提供原子合并接口，其他进程或
其他写入者可在读写之间改变同一值，跨进程协作需由写入方统一协调。

## 3.5 一个 session 装 base + split

全量会话接收一个 base APK 和零个或多个 split APK。描述符按 base、split 的顺序传入，每个描述符
对应一条 `size` / `md5` 记录，`size = 0` 表示长度未知。管道长度由记录提供，未知时给 `openWrite`
传 `-1`。读到流末尾后调用 `fd.checkError()`，识别可靠管道写端的 `closeWithError`。字节数、摘要
或管道校验失败时丢弃会话。所有写入流关闭后才能提交。

```kotlin
// installer：调用方交来的 IPackageInstaller；自己的 SELinux 域取不到 package service 时用它
const val INSTALL_REPLACE_EXISTING = 0x00000002   // PackageManager 隐藏常量
const val INSTALL_ALLOW_DOWNGRADE = 0x00000080

data class FileExpectation(val size: Long, val md5: String)
data class InstallMetadata(val packageName: String, val versionCode: Int)

fun installFromFds(
    installer: IPackageInstaller,
    userId: Int,                            // session 的目标用户
    fds: List<ParcelFileDescriptor>,
    expected: List<FileExpectation>,        // 每个描述符的 size / md5，顺序与 fds 相同
    metadata: InstallMetadata,
    timeoutMs: Long,
) {
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(metadata.packageName)
        setSize(expected.sumOf { it.size })
    }
    allowReplaceAndDowngrade(params)
    val sessionId = installer.createSession(
        params, "com.android.packageinstaller", userId,
    )
    val raw = installer.openSession(sessionId)
        ?: throw IllegalStateException("install session $sessionId unavailable")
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
    confirmInstalled(metadata.packageName, metadata.versionCode)
}

/** 请求同版本替换或降级，由系统决定是否接受。 */
fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
    runCatching {
        val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
        field.setInt(params, field.getInt(params) or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE)
    }   // 失败也继续：真正被拒会在 commit 回执里体现
}
```

On Android 9, `IPackageInstaller.createSession` returns a session ID before the caller opens the session. The owner can call `IPackageInstaller.abandonSession(sessionId)` with that ID even when opening the session failed. Android rejects an unknown session ID or a caller that lacks access. [`PackageInstaller.getSessionInfo(sessionId)`](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/services/core/java/com/android/server/pm/PackageInstallerService.java#L605-L612) returns `null` once the session disappears. [Android 9 PackageInstallerService](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/services/core/java/com/android/server/pm/PackageInstallerService.java#L537-L561)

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

带输入文件描述符的隐藏 `write` 属于 reverse 模式，AOSP 9 仅接受 shell 和 root UID。
系统 UID 写入时使用流式 `openWrite`。[AOSP PackageInstallerSession.java](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/services/core/java/com/android/server/pm/PackageInstallerSession.java#L652-L659)

收到成功回执后，可在目标用户中查询包版本。下例接受 `installed >= expected`，用来核对最低版本。

```kotlin
fun confirmInstalled(pkg: String, expected: Int) {
    val deadline = System.currentTimeMillis() + 15_000
    while (true) {
        val installed = runCatching { versionCode(pkg) }.getOrDefault(-1)
        if (installed >= expected) return
        if (System.currentTimeMillis() >= deadline) {
            throw IllegalStateException("installed $pkg but PackageManager reports $installed")
        }
        Thread.sleep(500)
    }
}
```

## 3.6 接收 commit 回执（没有 ProcessRecord 也能收）

缺少 ActivityManager `ProcessRecord` 的 `app_process` 进程使用 `IIntentSender.Stub` 直接接收状态。
`send` 方法签名需匹配设备的 Binder 接口。下例使用 API 28 的参数形状，等待成功、报告需确认或失败。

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
            ?: throw IllegalStateException("installing $pkg did not report a result")
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> throw SecurityException(
                "silent install of $pkg needs user action; check install_whitelist and the installer",
            )
            else -> throw IllegalStateException(
                "refused $pkg (status $status): ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
            )
        }
    }
}
```

## 3.7 卸载

`IPackageManager.deletePackageVersioned(VersionedPackage, observer, userId, flags)` 提交指定用户的
卸载。`VersionedPackage` 可传 `VERSION_CODE_HIGHEST` 选中已安装版本，observer 接收卸载结果。
`IPackageManager` 句柄指向 `system_server`，服务根据显式 `userId` 和当前 Binder 调用者判断作用域及权限。
服务检查 `DELETE_PACKAGES` 等卸载权限，设备也可通过 `onUserActionRequired` 反馈需要用户确认。

```kotlin
const val DELETE_SUCCEEDED = 1

fun uninstall(packageManager: IPackageManager, pkg: String, userId: Int) {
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
    packageManager.deletePackageVersioned(
        VersionedPackage(pkg, PackageManager.VERSION_CODE_HIGHEST), observer, userId, 0,
    )
    if (!latch.await(60, TimeUnit.SECONDS)) throw IllegalStateException("uninstall $pkg timed out")
    when (code.get()) {
        DELETE_SUCCEEDED -> Unit
        Int.MIN_VALUE + 1 -> throw SecurityException("user confirmation required")
        else -> throw IllegalStateException("PackageManager refused ($code)")
    }
}
```

主用户的 `userId` 为 `0`。管理资料使用自己的 `userId`。两者使用相同的 observer 回执接口，跨用户调用
还受系统的跨用户权限与设备策略约束。

## 3.8 谁在装：身份与 session 归属

`Binder.getCallingUid()` 返回发起当前 Binder 事务的进程 UID。转交 `IPackageInstaller` 服务句柄后，
后续事务按实际发送进程鉴权。[AOSP Binder.java](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/os/Binder.java)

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

- 上述 AOSP 9 接口将创建者的 UID 记录为 `installerUid`。`openSession` / `openWrite` / `commit` 检查
  会话持有者身份，服务允许 root 通过相应检查。转交会话句柄时，权限检查继续使用实际 Binder 调用者。
- UID 2000 的会话归 shell，进入 `INSTALL_FROM_ADB` 分支。安装目标用户由 `createSession` 明确指定。
- AOSP 9 的 `ActivityManager.checkComponentPermission` 对 system UID 和 root UID 返回
  `PERMISSION_GRANTED`，这影响使用该检查的 `INSTALL_PACKAGES`、`DELETE_PACKAGES` 和
  `WRITE_SECURE_SETTINGS`。设备可另行限制服务可达性、安装器身份和实际安装。
  [AOSP ActivityManager.java](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/app/ActivityManager.java)
