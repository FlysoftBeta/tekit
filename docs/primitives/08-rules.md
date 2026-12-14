# 8. 规则：Rewriter 路由

设备侧拦截 OEM MDM 云的请求：host + path 都是 glob，**第一条启用且命中的路由生效**，都不命中就
转发 origin。tekit 有两个 rewriter：

- 设备侧 `rewriter`（`Rules` + `RuleTable`），由 App 的 VPN 服务在 CONNECT 模式下运行；
- 主机侧 `boot/rewriter`（`routes.js`），由 boot host 在构建机/引导网络上运行。

两者的路由集不同：主机侧没有隐藏应用改写，也没有 local-admin 窗口；设备侧没有 `mocks` 配置，
开关来自 `AppConfig` 和本地管理窗口。

## 8.1 路由表

| 分组 | 接口 | 设备 rewriter | boot host rewriter |
| --- | --- | --- | --- |
| 本地策略覆盖 | `/mdm/teaManage/getTeaManageData` | `useLocalPolicy && localPolicy.teaManage` 时返回本地 body | `mocks.teaManage` 时返回嵌入 body |
| 本地策略覆盖 | `/mdm/getUserStrategyListV4` | `localPolicy.userStrategy` | `mocks.userStrategy` |
| 本地策略覆盖 | `/mdm/getDevStrategyListV4` | `localPolicy.devStrategy` | `mocks.devStrategy` |
| 本地策略覆盖 | `/mdm/site/getLatestWOBSiteListV6` | `localPolicy.wobSite` | `mocks.wobSite` |
| 本地策略覆盖 | `/mdm/site/getAppSiteV1` | `localPolicy.appSite` | `mocks.appSite` |
| 本地管理 | `/mdm/checkCodeV3` | 只在 `localAdmin` 窗口内；返回后关窗口 | `mocks.checkCode` |
| 本地管理 | `/mdm/sendMessageV3` | 只在 `localAdmin` 窗口内 | `mocks.sendMessage` |
| 遥测 | `/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | `blockTelemetry` | `mocks.insertViolationRecord`、`mocks.uploadViolation` |
| 遥测 | `dcp.changyan.com/dcp-upload/upload` | `blockTelemetry` | `mocks.dcpUpload` |
| 遥测 | `csmp.changyan.cn/admin/v3/log/upload` | `blockTelemetry` | `mocks.csmpUpload` |
| 拒绝 | `/mdm/dev/queryApplicationByConditionV7` | 始终 403 | `mocks.queryApplication` 时 403 |
| 登录方式改写 | `/mdm/loginWayV3` | 始终改写 `data.isMessageLogin=1` | `mocks.loginWay` 时改写 |
| 隐藏改写 | `api.changyan.com/mdm/getHidingApps` | 始终改写 | 无路由，透传 origin |
| 隐藏改写 | `xktptapi.changyan.com/mdm/getHidingApps`、`.../smdm/getHidingApps` | 始终改写 | 无路由，透传 origin |

host：`api.changyan.com`、`xktptapi.changyan.com`、`dcp.changyan.com`、`csmp.changyan.cn`。设备侧 host
匹配使用大小写不敏感的 glob；主机侧是大小写不敏感的 host + **精确 path**（忽略 query），第一条命中生效，
toggle 为 `false` 时该路由不命中、请求透传。

## 8.2 本地策略覆盖

这一组是**本地策略覆盖**：命中即用本地资产原样返回；资产从 `mock/` 原样拷贝，未格式化、未改写。

| 功能 | 接口 | 文件 |
| --- | --- | --- |
| 教师管理 | `/mdm/teaManage/getTeaManageData` | [teamanage.json](./rules/teamanage.json) |
| 用户策略 | `/mdm/getUserStrategyListV4` | [user.json](./rules/user.json) |
| 设备策略 | `/mdm/getDevStrategyListV4` | [dev.json](./rules/dev.json) |
| WOB 站点 | `/mdm/site/getLatestWOBSiteListV6` | [wob.json](./rules/wob.json) |
| 应用站点 | `/mdm/site/getAppSiteV1` | [appsite.json](./rules/appsite.json) |

设备侧：五个 body 作为 APK assets 从仓库 `mock/` 打进 App，由 `AndroidMockAssets` 读取；缺文件是
打包错误，不是“回源”。主机侧：`boot/scripts/build-mocks.js` 把同一批文件编译进
`boot/rewriter/mock.data.js`，改 `mock/` 后必须重新生成。

本目录的 `rules/*.json` 是同一批文件的参考拷贝，逐字节一致。

## 8.3 固定响应

和 8.2 同等对待，也是固定 body，只是设备侧写在 `Rules.kt` 常量里、主机侧写在 `routes.js` 常量里：

| 接口 | 文件 |
| --- | --- |
| `/mdm/checkCodeV3`、`/mdm/sendMessageV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | [mdm-ok.json](./rules/mdm-ok.json) |
| `dcp.changyan.com/dcp-upload/upload` | [dcp-ok.json](./rules/dcp-ok.json) |
| `csmp.changyan.cn/admin/v3/log/upload` | [csmp-ok.json](./rules/csmp-ok.json) |

三个 body 分别是
`{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}`、
`{"code":200,"message":"","data":""}` 和
`{"code":0,"message":"success","traceId":"TRACE_ID","data":""}`。设备侧三条的 Content-Type 都是
`application/json;charset=utf-8`；主机侧的 MDM 与 dcp 路由用路由表里的 legacy 写法
`application/json; charset=utf-8`，CSMP 路由用 `application/json;charset=utf-8`。CSMP 的
`traceId` 固定为占位值 `TRACE_ID`。

## 8.4 隐藏应用改写

响应体是「按 level 分组」的隐藏列表，桌面取 level 最高的一组生效。改写只做一件事：
把要隐藏的包并入最大 level 那组；已有的包不动，只把 `hidingFlag` 提到 1。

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

- `api.changyan.com` 的条目与 model 带 `class`；`xktptapi.changyan.com` 的**不带** `class`，其余结构一致。
- 只处理 `POST` + HTTP 200 + `Content-Encoding` 为 identity/gzip，且 `status` 缺失或为 200；其余原样放行。
- `data` 为空数组时新建一个 `level: 0` 的组；没有 numeric level 的组不参与合并。
- 响应体上限 4 MiB（解压后同样限制），超限不改写。
- 改写后去掉 `Content-Encoding` / `Content-Length`，没有 `Content-Type` 时补 `application/json;charset=utf-8`。
- 要隐藏的集合 = tekit 自己 + 已纳管的包 + 在途安装的包，去空、去重。

```kotlin
/** 把 packages 并入 level 最高的一组；没有可改的就返回 null（保持原响应）。 */
fun rewriteHighestLevel(data: JsonArray, packages: List<String>, style: HidingStyle): JsonArray? {
    var highest = Int.MIN_VALUE
    var index = -1
    data.forEachIndexed { i, element ->
        val level = ((element as? JsonObject)?.get("level") as? JsonPrimitive)
            ?.contentOrNull?.toIntOrNull() ?: return@forEachIndexed
        if (level > highest) { highest = level; index = i }
    }
    if (index < 0) return null
    val item = data[index] as JsonObject
    val hidden = item["appHide"] as? JsonArray ?: JsonArray(emptyList())
    val merged = mergeHidingEntries(hidden.toList(), packages, style)
    if (merged == hidden.toList()) return null
    return JsonArray(data.toMutableList().also {
        it[index] = JsonObject(item + ("appHide" to JsonArray(merged)))
    })
}

/** 已有的包只把 hidingFlag 置 1；缺的包补一条最小记录。 */
fun mergeHidingEntries(
    hides: List<JsonElement>,
    packages: List<String>,
    style: HidingStyle,
): List<JsonElement> {
    val result = hides.toMutableList()
    for (pkg in packages) {
        var found = false
        result.forEachIndexed { i, element ->
            val item = element as? JsonObject ?: return@forEachIndexed
            if ((item["packageName"] as? JsonPrimitive)?.contentOrNull != pkg) return@forEachIndexed
            found = true
            if ((item["hidingFlag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() != 1) {
                result[i] = JsonObject(item + ("hidingFlag" to JsonPrimitive(1)))
            }
        }
        if (!found) {
            result += buildJsonObject {
                put("appName", JsonPrimitive(""))
                put("hidingFlag", JsonPrimitive(1))
                put("packageName", JsonPrimitive(pkg))
                if (style == HidingStyle.API) {
                    put("class", JsonPrimitive("com.iflytek.edu.mdm.model.AppHide"))
                }
            }
        }
    }
    return result
}
```

请求方法不是 POST、响应不是 200，直接不改。改写失败或响应无法解析时按原响应返回，不把上游的
200 变成 500。

## 8.5 登录方式改写

`POST api.changyan.com/mdm/loginWayV3` 的响应把 `data.isMessageLogin` 固定为数字 `1`：已有该字段时
覆盖，缺失时补上；`data` 缺失或为 `null` 时新建 `{"isMessageLogin":1}`；`data` 是其他类型时响应
原样返回。

只处理 POST + HTTP 200 + identity/gzip + 4 MiB 以内的 JSON 对象响应，响应体里的 `status` 不参与
判断。其他响应原样透传。改写后去掉 `Content-Encoding` 与 `Content-Length`，没有 `Content-Type`
时补 `application/json;charset=utf-8`。

设备侧路由始终生效；主机侧路由由 `mocks.loginWay` 开关控制，只对 POST 请求把响应交给改写，
非 POST 请求按普通上游透传。主机侧 `upstream: false` 时该路由返回 404，不请求 origin；改写路由
对响应做有界缓冲，超过 4 MiB 时按原响应流式返回。

## 8.6 设备侧与主机侧的差异

| 行为 | 设备 rewriter | boot host rewriter |
| --- | --- | --- |
| 入口 | CONNECT（mihomo 把命中 host 送到本地端口） | HTTP/HTTPS listener，按 Host/path 匹配 |
| 开关 | `AppConfig`（`useLocalPolicy`、五个 endpoint 开关、`blockTelemetry`）+ local-admin 窗口 | `mocks.<name>` 配置 |
| 本地管理窗口 | 有；`checkCodeV3` 返回后关闭 | 无 |
| 登录方式改写 | 始终 | `mocks.loginWay`，需上游可用 |
| 隐藏改写 | 有 | 无；未命中路由直接透传 |
| 未命中 | 转发 origin | `upstream: true` 时转发 origin，`false` 时 404 |
| 错误 | 400/502 正文带原因；421/503 origin 响应改成 500 | 502，错误详情只进日志 |
