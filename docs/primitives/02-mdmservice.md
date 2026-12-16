# 2. iflytek mdmservice

OEM 的 MDM 服务进程（`com.iflytek.mdmservice`）把配置放在自己的库里，对外只开 ContentProvider。
通过 [01-provider](01-provider.md) 打开，写入即以 mdmservice 的 UID 落地，并触发它的观察者。

| 用途 | authority | URI |
| --- | --- | --- |
| 应用目录 `APP_INFO` | `com.iflytek.mdmservice.provider.AppInfoProvider` | `content://…/policy` |
| helper 策略 `HELPER_POLICY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` | `content://…/policy` |

uid 1000 用 calling package `android` 访问这两个 provider；uid 2000 的调用会被 provider 拒绝。

## 2.1 应用目录的列

写入用 DaoImpl 认的 camelCase key，读和 selection 用表列名（大写）。

| 写 key | 读列 | 说明 |
| --- | --- | --- |
| `appId` | `APP_ID` | 服务端的应用 id；与 `_id` 无关 |
| `name` | `NAME` | |
| `icon` | `ICON` | URL；空串写 null |
| `packageName` | `PACKAGE_NAME` | 行的匹配键 |
| `downloadUrl` | `DOWNLOAD_URL` | |
| `type` | `TYPE` | OEM 列表的 `type`（`source` 落在这里） |
| `size` | `SIZE` | |
| `versionCode` | `VERSION_CODE` | |
| `versionName` | `VERSION_NAME` | |
| `isLimitVersion` | `IS_LIMIT_VERSION` | 写 NULL |
| `appSignature` | `APP_SIGNATURE` | signer DER 的小写 hex MD5 |
| `md5` | `MD5` | base APK 文件的小写 hex MD5 |
| `rating` | `RATING` | 必须 Float |

其他要点：

- `insert` 返回的 `Uri` 末段是自增 `_id`，与 `appId` 无关；update/delete 按
  `PACKAGE_NAME=?` 匹配，不用返回的 URI。
- `projection` 与 `sortOrder` 会被 provider 丢弃；selection 用列名，如 `PACKAGE_NAME=?`。
- `INSTALL_TIME` / `UNINSTALL_TIME` 不写（保留原值）；`SOURCE` / `APP_TYPE` / `SHOW_HIDING` 没有可写 key。
- 更新 0 行命中就改走 insert，重试幂等。
- provider 是权威；写入后由 MDM 异步刷新，没有完成信号，读回决定结果。

refresh 广播形状：

```kotlin
context.sendBroadcast(Intent("com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA")
    .setComponent(ComponentName(
        "com.iflytek.mdmservice",
        "com.iflytek.mdmservice.receiver.MdmRefeshServiceData",
    ))
    .putExtra("isOnlyWhiteList", true)
    .putExtra("syncApplist", 1)
    .putExtra("serviceSyncWhiteUrl", true))
```

## 2.2 应用目录的 CRUD

```kotlin
val authority = "com.iflytek.mdmservice.provider.AppInfoProvider"
val uri = Uri.parse("content://$authority/policy")

withProvider(authority, userId) { provider ->               // 01 的句柄，一次复用
    // 读：selection 用列名
    val cursor = invoke(provider, uri, "query", Args(
        selection = "PACKAGE_NAME=?", selectionArgs = arrayOf(pkg),
    )) as Cursor
    val row = cursor.use { c -> if (c.moveToNext()) c.columns() else null }

    // 写：key 用 camelCase
    val values = ContentValues().apply {
        put("appId", appId); put("name", name); putNull("icon"); put("packageName", pkg)
        put("downloadUrl", url); put("type", type); put("size", size)
        put("versionCode", versionCode); put("versionName", versionName)
        putNull("isLimitVersion"); put("appSignature", signature); put("md5", md5)
        put("rating", rating.toFloat())
    }
    invoke(provider, uri, "insert", Args(values = values))

    // 改 / 删：按包名
    invoke(provider, uri, "update", Args(
        values = values, selection = "PACKAGE_NAME=?", selectionArgs = arrayOf(pkg),
    ))
    invoke(provider, uri, "delete", Args(
        selection = "PACKAGE_NAME=?", selectionArgs = arrayOf(pkg),
    ))
}

/** 把当前行读成“列名 → 值”；NULL 列为 null。 */
fun Cursor.columns(): Map<String, Any?> = buildMap {
    for (i in 0 until columnCount) {
        put(getColumnName(i), when (getType(i)) {
            FIELD_TYPE_INTEGER -> getLong(i)
            FIELD_TYPE_FLOAT -> getDouble(i)
            FIELD_TYPE_STRING -> getString(i)
            else -> null
        })
    }
}
```

## 2.3 helper 策略行

一行 = 一条 device policy 覆盖。`DEVICE` 列是 payload，`type` 是策略类型（`1` = USB enable，只有 > 0 才被读）。
值语义：`0` 禁用 / `1` 允许 / `2` 未设置。只按自己识别的 `DEVICE` 行读改写，其他行不动。

| 用途 | key / 列 | 值 |
| --- | --- | --- |
| 设备 payload | `device`（insert）/ `DEVICE`（selection） | `{3:1,19:1}` = USB(3) + ADB(19) 允许；`{2:1}` = 蓝牙允许 |
| 策略类型 | `type` | `1` |

```kotlin
val authority = "com.iflytek.mdmservice.provider.PolicyHelperProvider"
val uri = Uri.parse("content://$authority/policy")

withProvider(authority, userId) { provider ->
    val values = ContentValues().apply {
        put("device", device)          // insert 读小写 key
        put("type", 1)
    }
    // 原地 update 保住 _id：观察者看到连续允许
    val updated = invoke(provider, uri, "update", Args(
        values = values, selection = "DEVICE=?", selectionArgs = arrayOf(device),
    )) as? Int ?: 0
    if (updated == 0) {
        invoke(provider, uri, "insert", Args(values = values))
    }

    // 撤销
    invoke(provider, uri, "delete", Args(
        selection = "DEVICE=?", selectionArgs = arrayOf(device),
    ))
}
```

## 2.4 应用列表写入形状

- 行按 `PACKAGE_NAME` 匹配；已有行原地 update（保留 `_id`），没有行 insert。
- UPDATE 写整行新值，包括 `APP_INFO` 里的其它列。
- 批量写入不是事务，逐包执行；update 命中 0 行改走 insert，重复 apply 幂等。
- 行里的 `versionCode` / `versionName` / `md5` / `appSignature` 必须描述实际要装的那个 APK
  （安装后的目录校验见 [03](03-install.md#33-mdm-对已安装包的目录校验)）。
