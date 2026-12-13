# 2. iflytek mdmservice

OEM 的 MDM 服务进程（`com.iflytek.mdmservice`）把配置放在自己的库里，对外只开 ContentProvider。
通过 [01-provider](01-provider.md) 打开，写入即以 mdmservice 的 UID 落地，并触发它的观察者。

| 用途 | authority | URI |
| --- | --- | --- |
| 应用目录 `APP_INFO` | `com.iflytek.mdmservice.provider.AppInfoProvider` | `content://…/policy` |
| helper 策略 `HELPER_POLICY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` | `content://…/policy` |

`tekit-daemon`（uid 1000）用 calling package `android` 访问这两个 provider；`tekit-adb` 不能直接写
（会被 provider 拒绝），它把 `content insert/update` 放进 `/sdcard/tekit/row.sh`，由工程模式页面以
uid 1000 执行（见 [06](06-engineer-mode.md)）。

## 2.1 应用目录的列

写入用 DaoImpl 认的 camelCase key，读和 selection 用表列名（大写）。

| 写 key | 读列 | 说明 |
| --- | --- | --- |
| `appId` | `APP_ID` | 服务端的应用 id；与 `_id` 无关 |
| `name` | `NAME` | |
| `icon` | `ICON` | URL；空串写 null |
| `packageName` | `PACKAGE_NAME` | 行的匹配键 |
| `downloadUrl` | `DOWNLOAD_URL` | |
| `type` | `TYPE` | OEM 列表的 `type`；`SOURCE`/`APP_TYPE` 写不了 |
| `size` | `SIZE` | |
| `versionCode` | `VERSION_CODE` | |
| `versionName` | `VERSION_NAME` | |
| `isLimitVersion` | `IS_LIMIT_VERSION` | 写 NULL |
| `appSignature` | `APP_SIGNATURE` | signer DER 的小写 hex MD5 |
| `md5` | `MD5` | base APK 文件的小写 hex MD5 |
| `rating` | `RATING` | 必须 Float |

其他要点：

- `insert` 返回的 `Uri` 末段是自增 `_id`，与 `appId` 无关；单行 URI 的 update/delete 用的是 `APP_ID`。
- `projection` 与 `sortOrder` 会被 provider 丢弃；selection 用列名，如 `PACKAGE_NAME=?`。
- `INSTALL_TIME` / `UNINSTALL_TIME` 不写（保留默认/旧值）；`SOURCE` / `APP_TYPE` / `SHOW_HIDING` 没有可写 key。
- 更新 0 行命中就改走 insert，重试幂等。
- 写入后发 mdmservice 的 refresh 广播并等 2s；这是启发式等待，provider 仍是权威，下一次读决定结果。

## 2.2 应用目录的 CRUD

```kotlin
val authority = "com.iflytek.mdmservice.provider.AppInfoProvider"
val uri = Uri.parse("content://$authority/policy")

withProvider(authority) { provider ->                        // 01 的句柄，一次复用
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

/** 当前行的所有列，NULL 变 null。 */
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
值语义：`0` 禁用 / `1` 允许 / `2` 未设置。写自己的行，别动 OEM 的行。

| 用途 | key / 列 | 值 |
| --- | --- | --- |
| 设备 payload | `device`（insert）/ `DEVICE`（selection） | `{3:1,19:1}` = USB(3) + ADB(19) 允许；`{2:1}` = 蓝牙允许 |
| 策略类型 | `type` | `1` |

```kotlin
val authority = "com.iflytek.mdmservice.provider.PolicyHelperProvider"
val uri = Uri.parse("content://$authority/policy")

withProvider(authority) { provider ->
    val values = ContentValues().apply {
        put("device", device)          // insert 读小写 key
        put("type", 1)
    }
    // 原地 update 保住 _id：观察者看到的是“持续允许”，不是先删后加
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

`tekit-daemon` 只拥有这两行，`HELPER_POLICY` 的其它行保持不动。

## 2.4 应用列表写入规则

来自 [04](04-api-server.md) 的 `dataList` / `keepPackages`：

- 行按 `PACKAGE_NAME` 匹配；没被重写的行保留 `_id`。
- `dataList` 有、库里没有 → insert；两边都有且字段变了 → update；库里有的包既不在 `dataList` 也不在
  `keepPackages`、且不是 `app.tekit` → delete。这个删除规则覆盖 OEM 行：应用列表更新就是目录同步，
  删除的是商店条目，不是已安装包；最终哪些删除执行由 App 的 review 选择。
- `keepPackages` 是 App 已纳管、`mdmScope` 内和在途安装的包，这些行不删。
- 自己那一行永远不删、每次 App 握手后重写。
- 启动 reconcile 仍只删 `mdmScope` 内、已不在 `managedApps` 的行；它和应用列表更新是两条规则。
- 批量不是事务：update 命中 0 行就改走 insert，失败重试仍幂等。
- 行里的 `versionCode` / `versionName` / `md5` / `appSignature` 必须是实际要装的那个 APK 的，否则
  MDM 在 `PACKAGE_ADDED` 时会判定版本不符并静默卸载。
- 安装/卸载包与写/删行是分开的：`mdm.rowWrite` / `mdm.rowDelete` 只改目录，`mdm.install` /
  `mdm.uninstall` 只动包；系统应用卸载保留目录行。
