# 3. 包安装与卸载

以 system uid（1000）运行的 `tekit-daemon` 持 `INSTALL_PACKAGES`；shell uid（2000）创建 session 时
走 `INSTALL_FROM_ADB`。OEM 框架只在两个条件同时成立时才免确认：

1. 目标包在 `Settings.Global` 的 `install_whitelist` 里（分号包起来：`;a;b;`）；
2. session 的 installer 是它信任的 `com.android.packageinstaller`。

ng 有两个安装入口：

- `tekit-adb`（uid 2000，shell 域）在 bootstrap 里用自己创建的 session 安装 `app.tekit`；
- `tekit-daemon`（uid 1000）用 App 通过 bridge 交来的 `IPackageInstaller` 安装纳管应用和自身更新。
  App 只把 APK 读成 FD 传过来，daemon 不落 APK 文件。

共同流程：读 APK 元数据 → 写 `APP_INFO` 行 → 加白名单 → 一个 session 装完 → 回读版本号确认。

**先写 MDM 行，再装包。** MDM 在 `PACKAGE_ADDED` 时会按目录校验：没有对应行、或行里的
`versionCode` 与已装版本不符，包会被静默卸载。顺序反过来的中间态是“包在、行不在”（会被卸载），
而“行在、包没装”只是目录里多一行，下次对账删掉即可。

## 3.1 APK 元数据与签名

写 `APP_INFO` 行要的 `packageName` / `versionCode` / `versionName` / `appSignature` / `md5` 全部从 APK 读。
ng 里由发起安装的一侧读：

- App 的 `ManagedApps.inspect` 用 `PackageManager.getPackageArchiveInfo` 读用户选中的 APK；
- `tekit-adb` 的 `ApkMetadata` 用 shell 的 `PackageManager` 读推送到 `/data/local/tmp` 的 APK；
- `tekit-daemon` 不读 APK，它信任 App 给的 `MdmRow`，并在装完后用 `IPackageManager` 回读实际版本。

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
| `versionCode` | `info.longVersionCode`，截到 Int |
| `versionName` | `info.versionName`，空时用 `versionCode.toString()` |
| `appSignature` | `signingInfo.apkContentsSigners.firstOrNull() ?: signingCertificateHistory.firstOrNull()`，对 DER 取小写 hex MD5 |
| `md5` | base APK 文件的小写 hex MD5 |
| 名称 / 图标 | `getApplicationLabel` / `getApplicationIcon`（先设上面两个 sourceDir） |

坑：**Android 9 只靠 `GET_SIGNATURES` 收集归档签名**，flags 里少了它 `signingInfo` 为 null；
13+ 用 `PackageInfoFlags.of(...)`，旧版本用 int。archive 元数据里的 `applicationInfo` 只有设了
`sourceDir`/`publicSourceDir` 才能读 label/icon。

## 3.2 base 与 split

`mdm.install` 允许 1–8 个描述符：第一个写 `base.apk`，其余按顺序写 `splitN.apk`。ng 的 App 目前
只从一个选定的 APK 读元数据、传一个描述符，不做 bundletool 拆分或按 ABI/dpi/语言挑选分片；需要
多分片时由调用方按 base 在前、split 在后的顺序传。

## 3.3 先写应用目录行

列与写入规则见 [02](02-mdmservice.md)；行按包名匹配，更新 0 行命中就插入：

```kotlin
// provider / uri 来自 02 的 com.iflytek.mdmservice.provider.AppInfoProvider；values 的列见 02 的映射表
val updated = invoke(provider, uri, "update", Args(
    values = values, selection = "PACKAGE_NAME=?", selectionArgs = arrayOf(pkg),
)) as Int
if (updated == 0) {
    invoke(provider, uri, "insert", Args(values = values))
}
```

`values` 里的 `versionCode` / `versionName` / `md5` / `appSignature` 必须是这次要装的那个 APK 的
（怎么从 APK 读，见 3.1），否则 MDM 仍会判定版本不符。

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

`SettingsSecure` 指 [01](01-provider.md) 的 settings provider 封装：`tekit-daemon` 用 `android`
attribution，`tekit-adb` 用 `com.android.shell`。

## 3.5 一个 session 装 base + split

```kotlin
const val INSTALLER = "com.android.packageinstaller"
const val INSTALL_REPLACE_EXISTING = 0x00000002   // PackageManager 隐藏常量
const val INSTALL_ALLOW_DOWNGRADE = 0x00000080

fun sessionInstall(apks: List<File>, pkg: String, expectedVersion: Int, userId: Int, timeoutMs: Long) {
    val installer = packageManager().getPackageInstaller()
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "package installer unavailable")
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(pkg)
        setSize(apks.sumOf { it.length() })
    }
    allowReplaceAndDowngrade(params)
    val sessionId = installer.createSession(params, INSTALLER, userId)
    val raw = installer.openSession(sessionId)
        ?: throw RpcException(ErrorCode.INTERNAL, "install session $sessionId unavailable")
    val session = wrapSession(raw)

    val receiver = LocalIntentReceiver()
    try {
        apks.forEachIndexed { index, apk ->
            val name = if (index == 0) "base.apk" else "split$index.apk"
            session.openWrite(name, 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)          // 不 fsync 时 commit 可能读到缺页
            }
        }
        session.commit(receiver.intentSender())
    } catch (failure: Exception) {
        runCatching { session.abandon() }
        throw failure
    }
    receiver.awaitSuccess(pkg, timeoutMs)
    confirmInstalled(pkg, expectedVersion, userId)   // commit 成功 ≠ 已生效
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

ng 的 daemon 版本从 FD 读，不复制 APK 到路径：每个描述符 `dup()` 后套
`AutoCloseInputStream`，再 `openWrite(name)`、`copyTo`、`fsync`；调用方仍拥有原描述符。

版本回读：

```kotlin
fun confirmInstalled(pkg: String, expected: Int, userId: Int) {
    val deadline = System.currentTimeMillis() + 15_000
    while (true) {
        val installed = runCatching { versionCode(pkg, userId) }.getOrDefault(-1)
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

ng 的 daemon 先用 `getPackageInfo` 判断是否已安装：已经不存在就是成功；`onPackageDeleted` 返回
`DELETE_FAILED_INTERNAL_ERROR` 时再检查一次，仍然不存在也算成功。`app.tekit` 不走这条路径：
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

例外：设备改掉 system-uid 特判或进程被降权时，会退回 `checkPackage(1000, installer)` 而失败；以
`logcat` / `dmesg` 为准。

## 3.9 bootstrap 安装后的存储授权与 App 启动

`app.tekit` 要写 `/sdcard/tekit/daemon.sh`，但它自己的 uid 不能直接读工程模式页面能读的位置。
bootstrap 在安装完成后立即给它授予两个存储权限：

```kotlin
// IPackageManager.grantRuntimePermission 不在编译期桩里，按运行时方法反射调用
val grant = IPackageManager::class.java.getMethod(
    "grantRuntimePermission",
    String::class.java,
    String::class.java,
    Int::class.javaPrimitiveType,
)
for (permission in listOf(
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
)) {
    grant.invoke(packageManager, "app.tekit", permission, 0)
}
```

这是 shell uid 的 `GRANT_RUNTIME_PERMISSIONS` 权限，等价于 `pm grant` 会做的事，但不启动 `pm` 进程；
重复授权是 no-op，bootstrap 重跑幂等。授予失败会让 bootstrap 失败：没有这两个权限，App 写不了
`daemon.sh`，激活链路就断了。

随后 `tekit-adb` 用 `am start -W -n app.tekit/.MainActivity`（有 appConfig 时再带
`--es app.tekit.installer.APP_CONFIG <base64>`）启动 App。App 启动失败只记录日志，不回滚安装；
daemon 的启动属于 App 的激活流程，不属于 bootstrap。
