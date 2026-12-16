# 1. 外部 ContentProvider

`ActivityThread.systemMain()` 拿到的 system Context 没有 ActivityManager 的 ProcessRecord，
`context.contentResolver` 会被拒。这里走 `IActivityManager.getContentProviderExternal` 取
`IContentProvider`：调用以 provider 宿主进程的 UID 执行（MDM 的行就落在它自己的库里），
而且不需要 Context。

`tekit-adb`（uid 2000）用同一套机制访问 settings provider，但 calling package 必须是
`com.android.shell`：`android` 属于 uid 1000，settings provider 会按调用者 uid 校验包名并拒绝。
`tekit-daemon`（uid 1000）用 `android`。

## 1.1 取句柄（带重试）

```kotlin
private const val CALLING_PACKAGE = "android"   // uid 1000 的 attribution/tag

fun openProvider(authority: String, userId: Int): ProviderHandle {
    val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "activity manager is unavailable")
    val deadline = SystemClock.uptimeMillis() + 2_000
    while (true) {
        val token = Binder()
        val holder = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.getContentProviderExternal(authority, userId, token, CALLING_PACKAGE)
            } else {
                am.getContentProviderExternal(authority, userId, token)
            }
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "denied: $authority", failure)
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.UNAVAILABLE, "cannot open $authority", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "cannot open $authority", failure)
        }
        val provider = holder?.provider
        if (provider != null) return ProviderHandle(am, authority, token, userId, provider)
        // 开机 / 切换用户后 provider 可能还在启动，2s 内每 200ms 重试一次
        if (SystemClock.uptimeMillis() >= deadline) {
            throw RpcException(ErrorCode.UNAVAILABLE, "provider $authority unavailable")
        }
        SystemClock.sleep(200)
    }
}
```

`userId` 是本次打开的目标用户，句柄携带并在释放时使用同一个值。`ProviderClient.open` 不传
`userId` 时默认主用户 0：bridge 与 settings provider 使用 daemon 的目标用户，MDM、helper、login
等 OEM provider 固定主用户 0，`tekit-adb` 的 settings provider 使用主用户 0。

`ProviderHandle.close()` 用打开它的 binder 释放：API 29+ 调
`removeContentProviderExternalAsUser(authority, token, userId)`，SDK < 29 调
`removeContentProviderExternal(authority, token)`。释放可重复调用（`closed` 标记）。provider
死亡时释放会抛 `RemoteException`，本地没有资源要清，直接吞掉。

```kotlin
fun <T> withProvider(authority: String, userId: Int, block: (IContentProvider) -> T): T {
    val handle = openProvider(authority, userId)
    return try {
        block(handle.provider)
    } finally {
        handle.close()
    }
}
```

## 1.2 call()：Settings 这类 Binder 服务态 provider

9/10 上 `call(callingPackage, method, arg, extras)`、`call(callingPackage, authority, method, arg, extras)`；
12+ 首参是 `AttributionSource`。

```kotlin
fun call(provider: IContentProvider, authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val source = attributionSource(CALLING_PACKAGE)
        val m = provider.javaClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 5 &&
                it.parameterTypes[0].name == "android.content.AttributionSource"
        } ?: throw RpcException(ErrorCode.INTERNAL, "call(AttributionSource,…) is unavailable")
        return m.invoke(provider, source, authority, method, arg, extras) as Bundle?
    }
    return try {
        provider.call(CALLING_PACKAGE, authority, method, arg, extras)
    } catch (_: NoSuchMethodError) {
        provider.call(CALLING_PACKAGE, method, arg, extras)
    }
}

/** android.content.AttributionSource.Builder(uid).setPackageName(pkg).build() */
fun attributionSource(pkg: String): Any {
    val builder = Class.forName("android.content.AttributionSource\$Builder")
    val instance = builder.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
    builder.getMethod("setPackageName", String::class.java).invoke(instance, pkg)
    return builder.getMethod("build").invoke(instance)!!
}
```

Settings provider：authority 固定 `settings`，方法 `GET_secure / PUT_secure / GET_global / PUT_global`，
参数只有 `_user` 与 `value` 两个键。写 `null` 表示“未设置”。

settings provider 的句柄与 `_user` 传本次目标用户；`Settings.Secure` 是每用户设置，
`Settings.Global` 设备级。`tekit-daemon` 传 daemon 的目标用户，`tekit-adb` 传主用户 0。

`tekit-daemon`（uid 1000）用 `CALLING_PACKAGE = "android"`。`tekit-adb`（uid 2000）用同一套调用，
但 `CALLING_PACKAGE = "com.android.shell"`：`android` 属于 uid 1000，settings provider 按调用者 uid
校验包名，会直接拒绝。

```kotlin
fun getGlobal(key: String, userId: Int): String? = withProvider("settings", userId) { p ->
    call(p, "settings", "GET_global", key, Bundle().apply { putInt("_user", userId) })?.getString("value")
}

fun putGlobal(key: String, value: String?, userId: Int) = withProvider("settings", userId) { p ->
    call(p, "settings", "PUT_global", key, Bundle().apply {
        putInt("_user", userId)
        putString("value", value)
    })
}
```

## 1.3 CRUD：按参数类型选重载

query/insert/update/delete 在 9/11/12 上的参数个数与类型都不同（selection 从 String 进 Bundle，
12 首参换成 AttributionSource）。按类型填充比按 SDK 判断稳：OEM 会回移或漏掉个别重载。

```kotlin
class Args(
    val values: ContentValues? = null,
    val projection: Array<String>? = null,
    val selection: String? = null,
    val selectionArgs: Array<String>? = null,
)

private val STRINGS = Array<String>::class.java

fun invoke(provider: IContentProvider, uri: Uri, method: String, args: Args): Any? {
    val hasValues = args.values != null
    val candidate = provider.javaClass.methods
        .filter { it.name == method && it.parameterTypes.any { t -> t == ContentValues::class.java } == hasValues }
        .firstOrNull { supported(it.parameterTypes) }
        ?: throw RpcException(ErrorCode.INTERNAL, "no $method on this provider")
    val types = candidate.parameterTypes
    val inBundle = types.contains(Bundle::class.java)
    // 9 的 query 有两个数组（projection、selectionArgs），其余只有一个
    val arrays = when {
        types.count { it == STRINGS } == 2 -> listOf(args.projection, args.selectionArgs)
        method == "query" -> listOf(args.projection)
        else -> listOf(args.selectionArgs)
    }
    var nextArray = 0
    var selectionPassed = false
    val values = types.mapIndexed { index, type ->
        when (type) {
            ContentValues::class.java -> args.values
            Uri::class.java -> uri
            STRINGS -> arrays.getOrNull(nextArray++)
            Bundle::class.java -> if (args.selection == null) null else Bundle().apply {
                putString("android:query-arg-sql-selection", args.selection)
                putStringArray("android:query-arg-sql-selection-args", args.selectionArgs)
            }
            String::class.java -> when {
                index == 0 -> CALLING_PACKAGE
                inBundle || selectionPassed -> null
                else -> args.selection.also { selectionPassed = true }
            }
            else -> when (type.name) {
                "android.content.AttributionSource" -> attributionSource(CALLING_PACKAGE)
                "android.os.ICancellationSignal" -> null
                else -> throw RpcException(ErrorCode.INTERNAL, "unexpected ${type.name}")
            }
        }
    }.toTypedArray()
    return try {
        candidate.invoke(provider, *values)
    } catch (failure: InvocationTargetException) {
        throw mapError(failure.targetException ?: failure)
    }
}

private fun supported(types: Array<Class<*>>): Boolean = types.all {
    it == ContentValues::class.java || it == Uri::class.java || it == STRINGS ||
        it == Bundle::class.java || it == String::class.java ||
        it.name == "android.content.AttributionSource" || it.name == "android.os.ICancellationSignal"
}
```

返回值：`query` → `Cursor`，`insert` → `Uri`，`update` / `delete` → `Int`（`as? Int ?: 0`）。

`insert` 返回的 `Uri` 末段是 provider 自己的 `_id`，不要拿它当业务 id；单行 URI 的
update/delete 也按业务列匹配。

## 1.4 读 provider 里的文件

`openAssetFile` 4 参，首参 9/10 是 callingPackage、12+ 是 `AttributionSource`。

```kotlin
fun openAsset(provider: IContentProvider, uri: Uri): AssetFileDescriptor {
    val m = provider.javaClass.methods.firstOrNull {
        it.name == "openAssetFile" && it.parameterTypes.size == 4 &&
            (it.parameterTypes[0] == String::class.java ||
                it.parameterTypes[0].name == "android.content.AttributionSource")
    } ?: throw RpcException(ErrorCode.INTERNAL, "no openAssetFile")
    val caller = if (m.parameterTypes[0] == String::class.java) {
        CALLING_PACKAGE
    } else {
        attributionSource(CALLING_PACKAGE)
    }
    return m.invoke(provider, caller, uri, "r", null) as? AssetFileDescriptor
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "file absent: $uri")
}
```

`tekit-daemon` 用这条路径读 `content://com.iflytek.iflylogin.userdata/cylogin.json`（见
[04](04-api-server.md#43-登录态参数来源)）。读到的字节按 OEM 外部输入处理：有大小上界，结构不符报
`PROTOCOL`，不要当成“未登录”。

## 1.5 错误映射

| 抛出 | 含义 |
| --- | --- |
| `SecurityException` | PERMISSION_DENIED（权限/签名/包名不符） |
| `RemoteException` | UNAVAILABLE（provider 进程没了） |
| `FileNotFoundException` | UNAVAILABLE（文件不存在） |
| `InvocationTargetException` | 先 unwrap 再判，否则永远是 INTERNAL |
| `IllegalArgumentException` | BAD_REQUEST（参数形状不对） |
| `ReflectiveOperationException` / `LinkageError` | INTERNAL（反射或链接失败） |
| `RuntimeException` | INTERNAL |

provider 启动慢用重试覆盖（2s / 200ms），不要当成不可用。每个边界只转换一次；
`RpcException` 原样返回，不重复包装。
