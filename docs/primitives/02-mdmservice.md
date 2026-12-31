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
| `type` | `TYPE` | OEM 列表的 `type`（`source` 落在这里）；tekit-owned 行固定 `2` |
| `size` | `SIZE` | |
| `versionCode` | `VERSION_CODE` | |
| `versionName` | `VERSION_NAME` | |
| `isLimitVersion` | `IS_LIMIT_VERSION` | 写 NULL |
| `appSignature` | `APP_SIGNATURE` | signer DER 的小写 hex MD5 |
| `md5` | `MD5` | base APK 文件的小写 hex MD5 |
| `rating` | `RATING` | 必须 Float |

其他要点：

- `insert` 返回的 `Uri` 末段是自增 `_id`，与 `appId` 无关；tekit 的 update/delete 都用
  `PACKAGE_NAME=?` 按包名匹配，不用返回的 URI。
- `projection` 与 `sortOrder` 会被 provider 丢弃；selection 用列名，如 `PACKAGE_NAME=?`。
- `INSTALL_TIME` / `UNINSTALL_TIME` 不写（保留原值）；`SOURCE` / `APP_TYPE` / `SHOW_HIDING` 没有可写 key。
- 更新 0 行命中就改走 insert，重试幂等。
- `MdmCatalog.upsert/delete` 本身不发广播；refresh 由调用方发：`mdm.rowDelete`（确实删行时）、
  `mdm.install`、`update.install`、`mdm.appListApply`、`mdm.ownedWrite`（要求 refresh 时）、
  `system.dehydrate`、hydrate 转换的 `restoreTekit` 与 teardown 发，`mdm.rowWrite` 不发。发送后固定等
  2 s；服务没有完成信号，这是启发式等待，provider 是权威，下一次读决定结果。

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
SystemClock.sleep(2_000)
```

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

/** 把当前行读成“列名 → 值”；NULL 列为 null。tekit 的 `MdmCatalog.row` 按列名取值，缺失/NULL 用 MdmRow 默认值。 */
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

`tekit-daemon` 只拥有这两行，`HELPER_POLICY` 的其它行保持不动。

## 2.4 应用列表写入规则

来自 [04](04-api-server.md) 的 `dataList` / `keepPackages` 由 `mdm.appListPlan` / `mdm.appListApply`
处理。primitive 层只关心行匹配和写入形状：

- 行按 `PACKAGE_NAME` 匹配；已有行原地 update（保留 `_id`），没有行 insert。
- 两边都有时，只有 `NAME` 或 `VERSION_CODE` 不同才产生 UPDATE；UPDATE 写整行新值，包括 `APP_INFO`
  里的其它列。字段完全相同则不产生变更。
- `keepPackages` 内和 `app.tekit` 的 tekit-owned 行不进入 plan：列表同步既不更新它们，也不删除
  它们。当前行不在 `dataList`、不在 `keepPackages`、且不是 `app.tekit` → DELETE 候选；apply 只
  删除 App review 选中的条目。
- 一次 plan/apply 针对调用时的目录重新计算；批量不是事务，逐包写入；update 命中 0 行改走 insert，
  重复 apply 幂等。
- `keepPackages` 的组成和启动 `mdm.reconcile` 的范围规则是业务状态，见
  [architecture.md](../architecture.md#mdm-catalogue-and-application-list) 与
  [contracts.md](../contracts.md#method-table)。
- 行里的 `versionCode` / `versionName` / `md5` / `appSignature` 必须描述实际要装的那个 APK（安装
  前置条件与 MDM 的 `PACKAGE_ADDED` 校验见 [03](03-install.md)）。
- 目录与安装是两套接口：`mdm.rowWrite` / `mdm.ownedWrite` / `mdm.rowDelete` / `mdm.appListApply`
  只改 `APP_INFO`，`mdm.install` / `mdm.uninstall` 只动包；方法表见
  [contracts.md](../contracts.md#method-table)。
