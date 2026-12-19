# 2. iflytek mdmservice

`com.iflytek.mdmservice` 通过两个 ContentProvider 访问其数据库。应用目录描述应用及版本信息，
helper 策略记录设备策略覆盖项。Provider 在 MDM 服务的进程中写入数据，服务异步处理变更通知。

| 用途 | authority | URI |
| --- | --- | --- |
| 应用目录 `APP_INFO` | `com.iflytek.mdmservice.provider.AppInfoProvider` | `content://com.iflytek.mdmservice.provider.AppInfoProvider/policy` |
| helper 策略 `HELPER_POLICY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` | `content://com.iflytek.mdmservice.provider.PolicyHelperProvider/policy` |

这组 OEM 接口使用主用户的 Provider。UID 1000 以 `android` 归因访问，UID 2000 会遇到权限拒绝。
句柄取得方式见 [外部 ContentProvider](01-provider.md)。

## 2.1 应用目录的列

`ContentValues` 使用 `DaoImpl` 接受的驼峰键。`Cursor` 和 `selection` 使用大写列名。

| 写 key | 读列 | 说明 |
| --- | --- | --- |
| `appId` | `APP_ID` | 服务端的应用 id；与 `_id` 无关 |
| `name` | `NAME` | |
| `icon` | `ICON` | URL，空白值写 `NULL` |
| `packageName` | `PACKAGE_NAME` | 行的匹配键 |
| `downloadUrl` | `DOWNLOAD_URL` | |
| `type` | `TYPE` | OEM 列表的 `type`（`source` 落在这里） |
| `size` | `SIZE` | |
| `versionCode` | `VERSION_CODE` | |
| `versionName` | `VERSION_NAME` | |
| `isLimitVersion` | `IS_LIMIT_VERSION` | 写 NULL |
| `appSignature` | `APP_SIGNATURE` | 签名证书 DER 的小写十六进制 MD5，空白值写 `NULL` |
| `md5` | `MD5` | base APK 文件的小写十六进制 MD5，空白值写 `NULL` |
| `rating` | `RATING` | `Float` |

- `insert` 返回的 URI 以自增 `_id` 结尾。`appId` 是服务端应用标识，目录按 `PACKAGE_NAME=?` 匹配。
- Provider 忽略 `projection` 和 `sortOrder`。更新时保留 `INSTALL_TIME` / `UNINSTALL_TIME`。
  `SOURCE` / `APP_TYPE` / `SHOW_HIDING` 没有可写键。
- 刷新请求由服务异步处理，广播没有完成回执。通过 Provider 回读可核对目录行是否写入。

目录刷新使用显式广播，action、组件和 extras 形状如下。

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

    // 写入使用驼峰键
    val values = ContentValues().apply {
        put("appId", appId)
        put("name", name)
        putNull("icon")
        put("packageName", pkg)
        put("downloadUrl", url)
        put("type", type)
        put("size", size)
        put("versionCode", versionCode)
        put("versionName", versionName)
        putNull("isLimitVersion")
        put("appSignature", signature.takeIf { it.isNotBlank() })
        put("md5", md5.takeIf { it.isNotBlank() })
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

每行表示一条设备策略覆盖。`DEVICE` 保存策略内容，其完整字符串也是行匹配键。`type` 为策略类型，
`1` 对应 `HELPER_POLICY_USB_ENABLE`。策略内容中的值 `0` 表示禁用，`1` 表示允许，`2` 表示未设置。
更新和删除使用 `DEVICE=?` 精确匹配目标行。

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

- 先按 `PACKAGE_NAME` 更新整组可写字段，保留匹配行的 `_id`。`update` 返回 `0` 时插入。
- 每个 Provider 调用独立执行。批量更新可能部分完成，串行重试可按包名更新已写入的行。同包并发写入时，
  `update` 返回 `0` 到 `insert` 之间没有事务保护。
- `versionCode` / `versionName` / `md5` / `appSignature` 描述实际安装的 APK。
  [MDM 对已安装包的目录校验](03-install.md#33-mdm-对已安装包的目录校验)
