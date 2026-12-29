# 8. 规则：Rewriter 路由

设备侧拦截 OEM MDM 云的请求：host + path 都是 glob，**第一条启用且命中的路由生效**，都不命中就
转发 origin。tekit 有两个 rewriter：

- 设备侧 `rewriter`（`Rules` + `RuleTable`），由 App 的 VPN 服务在 CONNECT 模式下运行；
- 主机侧 `boot/rewriter`（`routes.js`），由 boot host 在构建机/引导网络上运行。

两者的路由集不同：主机侧没有隐藏应用改写，也没有 local-admin 窗口；设备侧没有 `mocks` 配置，
开关来自 `AppConfig` 和本地管理窗口。设备侧的启动与本地管理窗口流程见
[architecture.md#rewriter](../architecture.md#rewriter)。

## 8.1 路由表

设备侧的路由与启用条件：

| 分组 | 接口 | 设备侧启用条件 / 动作 |
| --- | --- | --- |
| 本地策略覆盖 | `/mdm/teaManage/getTeaManageData` | `useLocalPolicy && localPolicy.teaManage` 时返回本地 body |
| 本地策略覆盖 | `/mdm/getUserStrategyListV4` | `useLocalPolicy && localPolicy.userStrategy` |
| 本地策略覆盖 | `/mdm/getDevStrategyListV4` | `useLocalPolicy && localPolicy.devStrategy` |
| 本地策略覆盖 | `/mdm/site/getLatestWOBSiteListV6` | `useLocalPolicy && localPolicy.wobSite` |
| 本地策略覆盖 | `/mdm/site/getAppSiteV1` | `useLocalPolicy && localPolicy.appSite` |
| 本地管理 | `/mdm/checkCodeV3` | 只在 `localAdmin` 窗口内；返回后关窗口 |
| 本地管理 | `/mdm/sendMessageV3` | 只在 `localAdmin` 窗口内 |
| 遥测 | `/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | `blockTelemetry` |
| 遥测 | `/tablet/v2/device/metricReport` | `blockTelemetry` |
| 遥测 | `dcp.changyan.com/dcp-upload/upload` | `blockTelemetry` |
| 遥测 | `csmp.changyan.cn/admin/v3/log/upload` | `blockTelemetry` |
| 拒绝 | `/mdm/dev/queryApplicationByConditionV7` | 始终 403 |
| 登录方式改写 | `/mdm/loginWayV3` | 始终改写 `data.isMessageLogin=1` |
| 隐藏改写 | `api.changyan.com/mdm/getHidingApps` | 始终改写 |
| 隐藏改写 | `xktptapi.changyan.com/mdm/getHidingApps`、`.../smdm/getHidingApps` | 始终改写 |

设备侧 host 是 `api.changyan.com`、`xktptapi.changyan.com`、`dcp.changyan.com`、`csmp.changyan.cn`。
设备侧 host glob 大小写不敏感、path glob 区分大小写，query 不参与匹配；主机侧是大小写不敏感的
host + 精确 path（忽略 query），第一条命中生效，toggle 为 `false` 的路由不命中、请求按未命中处理。
主机侧的路由与 `mocks.<toggle>` 对照表见
[boot/README.md](../../boot/README.md#rewriter-routes)。

## 8.2 本地策略覆盖

这一组是本地策略覆盖：命中即用本地资产原样返回。

| 功能 | 接口 | 文件 |
| --- | --- | --- |
| 教师管理 | `/mdm/teaManage/getTeaManageData` | [teamanage.json](./rules/teamanage.json) |
| 用户策略 | `/mdm/getUserStrategyListV4` | [user.json](./rules/user.json) |
| 设备策略 | `/mdm/getDevStrategyListV4` | [dev.json](./rules/dev.json) |
| WOB 站点 | `/mdm/site/getLatestWOBSiteListV6` | [wob.json](./rules/wob.json) |
| 应用站点 | `/mdm/site/getAppSiteV1` | [appsite.json](./rules/appsite.json) |

设备侧：五个 body 作为 APK assets 从仓库 `mock/` 打进 App（`vpn` 的
`sourceSets["main"].assets.srcDir("../mock")`），由 `AndroidMockAssets` 读取；缺文件会在 VPN 启动时
抛错，不按“回源”处理。主机侧：`boot/scripts/build-mocks.js` 解析 `mock/*.json` 后用
`JSON.stringify` 写进 `boot/rewriter/mock.data.js`，改 `mock/` 后要重新生成（发布工具会运行这一步）。

本目录的 `rules/*.json` 中，五个策略体是 `mock/` 同名文件的参考拷贝，逐字节一致；
`mdm-ok.json`、`dcp-ok.json`、`csmp-ok.json`、`metric-report-ok.json` 是固定成功响应。

## 8.3 固定响应

和 8.2 同等对待，也是固定 body，只是设备侧写在 `Rules.kt` 常量里、主机侧写在 `routes.js` 常量里：

| 接口 | 文件 |
| --- | --- |
| `/mdm/checkCodeV3`、`/mdm/sendMessageV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | [mdm-ok.json](./rules/mdm-ok.json) |
| `/tablet/v2/device/metricReport` | [metric-report-ok.json](./rules/metric-report-ok.json) |
| `dcp.changyan.com/dcp-upload/upload` | [dcp-ok.json](./rules/dcp-ok.json) |
| `csmp.changyan.cn/admin/v3/log/upload` | [csmp-ok.json](./rules/csmp-ok.json) |

四个 body 分别是
`{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}`、
`{"code":200,"message":"","data":""}`、
`{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` 和
`{"code":200,"msg":"success","data":"{\"batchResult\":\"OK\",\"groups\":[]}"}`。设备侧固定响应都用
`application/json;charset=utf-8`；主机侧的固定 MDM 成功体与 dcp 路由用
`application/json; charset=utf-8`（`LEGACY_JSON_CONTENT_TYPE`），CSMP 与 metricReport 路由用
`application/json;charset=utf-8`。CSMP 的 `traceId` 固定为占位值 `TRACE_ID`。

## 8.4 隐藏应用改写

响应体是「按 level 分组」的隐藏列表，桌面取 level 最高的一组生效。改写把要隐藏的包并入最大 level
那组；该组里已有的包不重复添加，只把 `hidingFlag` 置 1，其他组的条目保持原样。

```json
{
  "status": "200",
  "data": [
    { "level": 0, "appHide": [
        { "appName": "", "hidingFlag": 1, "packageName": "com.example.one",
          "class": "com.iflytek.edu.mdm.model.AppHide" }
    ], "class": "com.iflytek.edu.mdm.model.AppHideModel" }
  ]
}
```

- 新补的条目与新建的 model：`api.changyan.com` 带 `class`；`xktptapi.changyan.com` 的**不带**
  `class`，其余结构一致。
- 只处理 `POST` + HTTP 200 + `Content-Encoding` 缺失或为 identity/gzip，且 `status` 缺失或为 200；
  其余原样放行。
- `data` 为空数组时新建一个 `level: 0` 的组；没有 numeric level 的组不参与合并，整个 `data` 没有
  数字 level 时不改写。
- 响应体上限 4 MiB（解压后同样限制），超限不改写。
- 改写后去掉 `Content-Encoding` / `Content-Length`，没有 `Content-Type` 时补
  `application/json;charset=utf-8`。
- 要隐藏的集合 = tekit 自己 + 已纳管的包 + 在途安装的包，去空、去重。

```kotlin
private fun rewriteHighestLevel(
    data: JsonArray,
    packages: List<String>,
    style: HidingStyle,
): JsonArray? {
    var highestLevel = Int.MIN_VALUE
    var highestIndex = -1
    data.forEachIndexed { index, element ->
        val item = element as? JsonObject ?: return@forEachIndexed
        val level = (item["level"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: return@forEachIndexed
        if (level > highestLevel) {
            highestLevel = level
            highestIndex = index
        }
    }
    if (highestIndex < 0) return null
    val item = data[highestIndex] as JsonObject
    val hidden = item["appHide"] as? JsonArray ?: JsonArray(emptyList())
    val merged = mergeHidingEntries(hidden.toList(), packages, style)
    if (merged == hidden.toList()) return null
    val result = data.toMutableList()
    result[highestIndex] = JsonObject(item + ("appHide" to JsonArray(merged)))
    return JsonArray(result)
}

private fun mergeHidingEntries(
    hides: List<JsonElement>,
    packages: List<String>,
    style: HidingStyle,
): List<JsonElement> {
    val result = hides.toMutableList()
    for (packageName in packages) {
        var found = false
        for (index in result.indices) {
            if (result[index].packageName() != packageName) continue
            found = true
            val item = result[index] as? JsonObject ?: continue
            val flag = (item["hidingFlag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            if (flag != 1) {
                result[index] = JsonObject(item + ("hidingFlag" to JsonPrimitive(1)))
            }
        }
        if (!found) result += hidingEntry(packageName, style)
    }
    return result
}

private fun hidingEntry(packageName: String, style: HidingStyle): JsonObject = buildJsonObject {
    put("appName", JsonPrimitive(""))
    put("hidingFlag", JsonPrimitive(1))
    put("packageName", JsonPrimitive(packageName))
    if (style == HidingStyle.API) put("class", JsonPrimitive("com.iflytek.edu.mdm.model.AppHide"))
}

private fun hidingModel(level: Int, appHide: List<JsonElement>, style: HidingStyle): JsonObject =
    buildJsonObject {
        put("appHide", JsonArray(appHide))
        put("level", JsonPrimitive(level))
        if (style == HidingStyle.API) {
            put("class", JsonPrimitive("com.iflytek.edu.mdm.model.AppHideModel"))
        }
    }

private fun JsonElement.packageName(): String? =
    ((this as? JsonObject)?.get("packageName") as? JsonPrimitive)?.contentOrNull
```

请求方法不是 POST、响应不是 200，直接不改。改写失败或响应无法解析时按原响应返回，不把上游的
200 变成 500。

## 8.5 登录方式改写

`POST api.changyan.com/mdm/loginWayV3` 的响应把 `data.isMessageLogin` 固定为数字 `1`：已有该字段时
覆盖，缺失时补上；`data` 缺失或为 `null` 时新建 `{"isMessageLogin":1}`；`data` 是其他类型时响应
原样返回。

只处理 POST + HTTP 200 + `Content-Encoding` 缺失或为 identity/gzip + 4 MiB 以内的 JSON 对象响应，
响应体里的 `status` 不参与判断。其他响应原样透传。改写后去掉 `Content-Encoding` 与
`Content-Length`，没有 `Content-Type` 时补 `application/json;charset=utf-8`。

设备侧路由始终生效；主机侧路由由 `mocks.loginWay` 开关控制，只对 POST 请求把响应交给改写，
非 POST 请求按普通上游透传。主机侧 `upstream: false` 时该路由返回 404，不请求 origin；改写路由
对响应做有界缓冲，超过 4 MiB 时按原响应流式返回。

## 8.6 设备侧与主机侧的差异

| 行为 | 设备 rewriter | boot host rewriter |
| --- | --- | --- |
| 入口 | CONNECT（mihomo 把命中 host 送到本地端口） | HTTP/HTTPS listener，按 Host/path 匹配 |
| 开关 | `AppConfig`（`useLocalPolicy`、五个 endpoint 开关、`blockTelemetry`）+ local-admin 窗口；其余路由始终启用 | `mocks.<name>` 配置 |
| 本地管理窗口 | 有；`checkCodeV3` 返回后关闭 | 无 |
| 登录方式改写 | 始终 | `mocks.loginWay`，需上游可用 |
| 隐藏改写 | 有 | 无；命中的请求按未命中处理 |
| 未命中 | 转发 origin | `upstream: true` 时转发 origin，`false` 时 404 |
| 错误 | 400/502 正文带原因；421/503 origin 响应返回 500 | 上游错误 502，错误详情只进日志 |
