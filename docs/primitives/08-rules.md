# 8. OEM MDM 接口与响应形状

这里只记 OEM MDM 相关 host/path、响应字段形状与外部输入约束。

## 8.1 host

| host | 用途 |
| --- | --- |
| `api.changyan.com` | MDM API；应用列表、隐藏应用列表、登录方式等 |
| `xktptapi.changyan.com` | 隐藏应用列表的第二 host |
| `dcp.changyan.com` | 遥测上传 `/dcp-upload/upload` |
| `csmp.changyan.cn` | 日志上传 `/admin/v3/log/upload` |

需要鉴权的 API 请求的签名与表单形状见 [04](04-api-server.md)。

## 8.2 隐藏应用列表

接口：

- `api.changyan.com/mdm/getHidingApps`
- `xktptapi.changyan.com/mdm/getHidingApps`
- `xktptapi.changyan.com/smdm/getHidingApps`

响应体是“按 level 分组”的隐藏列表，桌面取 level 最高的一组生效：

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

- `status` 是响应状态字段；`data` 是分组数组；`data[].level` 是数字；`data[].appHide` 是该组的应用数组。
- `appHide` 条目字段：`appName`、`hidingFlag`、`packageName`、`class`；`hidingFlag` 为 `1` 表示隐藏。
- `api.changyan.com` 的条目与分组带 `class`；`xktptapi.changyan.com` 的**不带** `class`，其余结构一致。
- 没有数字 `level` 的分组不参与按最高 level 的选取。

## 8.3 登录方式字段

`POST api.changyan.com/mdm/loginWayV3` 的响应是 JSON 对象；`data` 是对象时，`data.isMessageLogin` 是
数字字段（`1` 表示短信登录）。`data` 缺失或为 `null` 时没有这个字段；`data` 为其他类型时不是该响应形状。

## 8.4 成功响应体形状

OEM SDK 对部分接口期望固定形状的成功响应体：

| 接口 | 响应体 |
| --- | --- |
| `/mdm/checkCodeV3`、`/mdm/sendMessageV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | `{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}` |
| `dcp.changyan.com/dcp-upload/upload` | `{"code":200,"message":"","data":""}` |
| `csmp.changyan.cn/admin/v3/log/upload` | `{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` |

CSMP 的 `traceId` 固定为占位值 `TRACE_ID`。

## 8.5 响应数据资产

下列响应体是 OEM 接口的参考样本，属于 primitive 本身。字段形状、固定响应与示例数据一起构成
可以重建 rewriter 行为的平台事实；这些文件直接随 primitive 保存，不依赖其他目录。

| 接口 | 响应数据 |
| --- | --- |
| `/mdm/teaManage/getTeaManageData` | [rules/teamanage.json](rules/teamanage.json) |
| `/mdm/getUserStrategyListV4` | [rules/user.json](rules/user.json) |
| `/mdm/getDevStrategyListV4` | [rules/dev.json](rules/dev.json) |
| `/mdm/site/getLatestWOBSiteListV6` | [rules/wob.json](rules/wob.json) |
| `/mdm/site/getAppSiteV1` | [rules/appsite.json](rules/appsite.json) |
| `/mdm/checkCodeV3`、`/mdm/sendMessageV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | [rules/mdm-ok.json](rules/mdm-ok.json) |
| `dcp.changyan.com/dcp-upload/upload` | [rules/dcp-ok.json](rules/dcp-ok.json) |
| `csmp.changyan.cn/admin/v3/log/upload` | [rules/csmp-ok.json](rules/csmp-ok.json) |

## 8.6 外部响应约束

- 外部响应不可信：压缩体与解压后的长度都要有界，按边读边计数的方式读取，不信任声明的长度。
- 响应可能是 gzip；解压后解析 JSON。不是合法 JSON、结构不符、待处理字段类型不对、或超过上限时，
  按原响应透传，不把上游的 200 变成错误响应。
- 对响应内容做修改前先校验方法、状态与字段类型；不确定时保持原响应，不做猜测性改写。
