# 8. OEM MDM 接口与响应形状

OEM MDM 接口用主机名和路径区分。隐藏应用、登录方式、策略样本与上传回执各自有独立的响应格式。

## 8.1 host

| 主机名 | 用途 |
| --- | --- |
| `api.changyan.com` | 应用列表、隐藏应用列表、登录方式与策略数据 |
| `xktptapi.changyan.com` | 隐藏应用列表 |
| `dcp.changyan.com` | 遥测上传 `/dcp-upload/upload` |
| `csmp.changyan.cn` | 日志上传 `/admin/v3/log/upload` |

需要鉴权的 API 使用 [OEM MDM SDK 请求头与表单](04-api-server.md)。

## 8.2 隐藏应用列表

隐藏应用列表的接口如下。

- `api.changyan.com/mdm/getHidingApps`
- `xktptapi.changyan.com/mdm/getHidingApps`
- `xktptapi.changyan.com/smdm/getHidingApps`

响应是按 `level` 分组的 JSON 对象。桌面采用等级最高的分组。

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

| JSON 路径 | 内容 |
| --- | --- |
| `status` | 响应状态 |
| `data` | 分组数组 |
| `data[].level` | 分组等级。最高等级从可解析为整数的值中选取。 |
| `data[].appHide` | 应用条目数组。条目有 `appName`、`hidingFlag` 和 `packageName`。`hidingFlag` 取 `1` 表示隐藏。 |
| `data[].class`、`data[].appHide[].class` | `api.changyan.com` 格式使用的 OEM 类型名，见上例。`xktptapi.changyan.com` 格式省略这两个字段。 |

## 8.3 登录方式字段

`POST api.changyan.com/mdm/loginWayV3` 返回 JSON 对象。`data` 作为对象时，数字字段
`data.isMessageLogin` 取 `1` 表示短信登录。`data` 也允许缺失或为 `null`，两种情况下均没有登录方式字段。

## 8.4 成功响应体形状

下表是 OEM SDK 识别的成功响应样本。HTTP 状态为 `200`，响应类型为 `application/json;charset=utf-8`。

| 接口 | 响应体 |
| --- | --- |
| `/mdm/checkCodeV3`、`/mdm/sendMessageV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | `{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}` |
| `dcp.changyan.com/dcp-upload/upload` | `{"code":200,"message":"","data":""}` |
| `csmp.changyan.cn/admin/v3/log/upload` | `{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` |

CSMP 的 `traceId` 固定为占位值 `TRACE_ID`。

## 8.5 响应数据资产

下表将接口路径对应到本目录的 JSON 响应样本。策略样本和固定成功响应均以完整响应体保存。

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

JSON 响应处理接受 POST 请求收到的非空 HTTP `200` 响应，内容编码可省略或为 `identity`、`gzip`。
对原始字节与解压后字节分别计数，在有限的读取范围内按 UTF-8 解码 JSON 对象。
编码不支持、响应超限、JSON 无效或字段结构不符时，保留上游响应。
