# 4. API server（鉴权与调用）

需要鉴权的请求都发往 `https://api.changyan.com`。没有 boot network 时由 **App 直接** 用平台 TLS
发到 origin：不走设备 rewriter、不走 loopback，也没有本地 MITM。检测到 boot network 时，请求走
boot 主机的私有 `POST /…/passthrough`（同一张 rewriter 证书、App 端 pin），由 boot 主机转发到 origin，
避开公共 listener 对 V7 的固定 403；这不是 v1 的 WebSocket passthrough。设备侧 rewriter 只处理
OEM SDK 自己发出的那些路由（见 [08](08-rules.md)）。

鉴权由三部分组成：header 里的 HMAC、表单里的 `sign`、以及登录态参数。

## 4.1 鉴权头

| header | 值 |
| --- | --- |
| `S-Auth-Nonce` | 每次请求新 UUID |
| `S-Auth-Version` | `1` |
| `S-Auth-Timestamp` | 毫秒时间戳，与表单里的 `timeStamp` 相同 |
| `S-Auth-GroupId` | `GROUP_ID` |
| `S-Auth-AppId` | `APP_ID` |
| `S-Auth-Stage` | `RELEASE` |
| `S-Auth-Signature` | 见下式 |
| `User-Agent` | `ShieldAndroidSDK` |
| `S-SDK-Version` | `1.0.6` |
| `Content-Type` | `application/x-www-form-urlencoded` |

`S-Auth-Signature` = `Base64(HMAC-SHA256(APP_SECRET, path + "|" + nonce + "|" + timestamp + "|" + appId))`。

`APP_ID` / `APP_SECRET` / `GROUP_ID` 是 OEM MDM SDK 凭据：构建时从 gitignored 的
`develop/release/mdm-sdk.properties` 读入，编译成 `BuildConfig.MDM_SDK_APP_ID`、
`MDM_SDK_APP_SECRET`、`MDM_SDK_GROUP_ID`。仓库里没有默认值；缺任一项时 `form()` 直接报
`INTERNAL`，不要发一个没签名的请求。

## 4.2 表单签名

`param` 是 `TreeMap` 序列化出的紧凑 JSON（自然序、无空格）；签的是拼上 `timeStamp` 后**转小写**的源串：

```kotlin
fun applicationList(login: IflyLoginState): MdmRequest {
    require(login.loggedIn)
    val params = TreeMap<String, String>().apply {
        put("classId", login.classId)
        put("devId", Build.MODEL)
        put("platformId", "563542604814225408")
        put("schoolId", login.schoolId)
        put("serviceDueFlag", "0")
        if (login.userId.toLongOrNull()?.let { it > 0 } == true) put("userId", login.userId)
    }
    return form("/mdm/dev/queryApplicationByConditionV7", params)
}

fun form(path: String, params: TreeMap<String, String>): MdmRequest {
    val timestamp = System.currentTimeMillis().toString()
    val json = params.toJson()                                  // TreeMap 自然序、无空格
    // 签的是小写化源串，不是发送的 JSON
    val source = "param=$json&timeStamp=$timestamp".lowercase(Locale.ROOT)
    val salt = newSalt()
    val sign = interleave(md5Hex((source + salt).toByteArray()), salt)   // 48 字符
    val body = "param=${URLEncoder.encode(json, "UTF-8")}&sign=$sign&timeStamp=$timestamp"
    val nonce = UUID.randomUUID().toString()
    return MdmRequest(
        path = path,
        headers = listOf(
            "S-Auth-Nonce" to nonce, "S-Auth-Version" to "1",
            "S-Auth-Timestamp" to timestamp, "S-Auth-GroupId" to GROUP_ID,
            "User-Agent" to "ShieldAndroidSDK", "S-SDK-Version" to "1.0.6",
            "S-Auth-Stage" to "RELEASE", "S-Auth-AppId" to APP_ID,
            // Base64(HMAC-SHA256(appSecret, "path|nonce|timestamp|appId"))
            "S-Auth-Signature" to sign(path, nonce, timestamp, APP_ID, APP_SECRET),
            "Content-Type" to "application/x-www-form-urlencoded",
        ),
        body = body.toByteArray(),
    )
}

fun sign(path: String, nonce: String, timestamp: String, appId: String, secret: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    return Base64.getEncoder().encodeToString(
        mac.doFinal("$path|$nonce|$timestamp|$appId".toByteArray()),
    )
}

/** 紧凑 JSON：只转义 \ 和 "。 */
fun TreeMap<String, String>.toJson(): String =
    entries.joinToString(",", "{", "}") { (k, v) -> "\"${k.esc()}\":\"${v.esc()}\"" }

fun String.esc() = replace("\\", "\\\\").replace("\"", "\\\"")

/** digest[2i] + salt[i] + digest[2i+1]。 */
fun interleave(digest: String, salt: String): String = buildString {
    for (i in salt.indices) { append(digest[i * 2]); append(salt[i]); append(digest[i * 2 + 1]) }
}

fun md5Hex(bytes: ByteArray): String = MessageDigest.getInstance("MD5").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** 两个 8 位随机数拼成 16 位。 */
fun newSalt(): String {
    val random = SecureRandom()
    return (random.nextInt(99_999_999).toString() + random.nextInt(99_999_999)).padEnd(16, '0')
}
```

## 4.3 登录态（参数来源）

登录态在 `com.iflytek.iflylogin.userdata` 的 `content://…/cylogin.json` asset 里。App 不直接打开
这个 provider：它调用 `ifly.login`，由 `tekit-daemon`（uid 1000，`android` attribution）每次现读，
不缓存（切账号立刻可见）。字段与判据：

| 字段 | 含义 |
| --- | --- |
| `userInfo.id` | 用户 id；缺失、空、`"0"` 都算未登录 |
| `userInfo.classInfo[0].schoolId` | 学校 id；缺失即未登录 |
| `userInfo.classInfo[0].id` | 班级 id；缺失即未登录 |
| `userInfo.grantType` | 本机产品线（如 `p_qzk5`）；用于按应用列表条目的 `proIds` 过滤，不影响登录判定 |

不是 JSON、或结构不符，是与“未登录”不同的错误——报 `PROTOCOL`，不要吞成未登录。

```kotlin
fun parseLogin(json: String): IflyLoginState = try {
    val user = LoginJson.parseToJsonElement(json).jsonObject["userInfo"]?.jsonObject
    val classInfo = user?.get("classInfo")?.jsonArray?.firstOrNull()?.jsonObject
    val userId = user?.get("id").text()
    val schoolId = classInfo?.get("schoolId").text()
    val classId = classInfo?.get("id").text()
    val grantType = user?.get("grantType").text().orEmpty()
    if (userId.isNullOrBlank() || userId == "0" || schoolId.isNullOrBlank() || classId.isNullOrBlank()) {
        IflyLoginState()
    } else {
        IflyLoginState(userId = userId, schoolId = schoolId, classId = classId, grantType = grantType)
    }
} catch (failure: IllegalArgumentException) {
    throw RpcException(ErrorCode.PROTOCOL, "login file unreadable", failure)
}

private val LoginJson = Json { ignoreUnknownKeys = true; isLenient = true }
private fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
```

登录态不缓存，每次用都重新调用 `ifly.login`；App 不注册 content observer，也不继续用旧值。
provider 的数据在 credential-encrypted storage，`tekit-daemon` 只在用户解锁后读；登录文件读取失败
要按错误返回，不能显示成未登录。

## 4.4 一个需要鉴权的接口：应用列表

```
POST /mdm/dev/queryApplicationByConditionV7
```

| 参数 | 值 |
| --- | --- |
| `classId` | 登录态里的班级 id |
| `devId` | `Build.MODEL` |
| `platformId` | `563542604814225408` |
| `schoolId` | 登录态里的学校 id |
| `serviceDueFlag` | `0` |
| `userId` | 登录态用户 id，**只有转成数字 > 0 才发** |

App 用 `ApiClient` 直接发 HTTPS POST，`instanceFollowRedirects = false`，非 2xx 映射成
`UNAVAILABLE`（5xx/408/429）或 `INTERNAL`。响应上传给 `tekit-daemon`，由它按 [02](02-mdmservice.md)
的规则写 `APP_INFO`；上传体是 gzip 过的 JSON：

```json
{ "dataList": [ AppListEntry… ], "keepPackages": ["com.example.one", "com.example.two"] }
```

| `AppListEntry` 字段 | 写入 `APP_INFO` 的 key |
| --- | --- |
| `appId` | `appId` |
| `name` | `name` |
| `iconUrl` | `icon` |
| `packageName` | `packageName` |
| `downloadUrl` | `downloadUrl` |
| `signature` | `appSignature` |
| `md5` | `md5` |
| `size` | `size` |
| `versionCode` | `versionCode` |
| `versionName` | `versionName` |
| `rating` | `rating`（Float） |
| `source` | `type` |

`keepPackages` 是“即使不在 `dataList` 里也不要删”的包：App 已纳管、在 `mdmScope` 内和仍在安装的
包。其余目录行（包括 OEM 行）都是删除候选；最终哪些删除执行由 App 的 review 选择，daemon 只执行
选中的 `(package, change)`。

## 4.5 响应解码与校验

上传/响应都可能来自另一个进程或外部服务，不可信；gzip 必须有界解压，不能直接 `readBytes()` 再
`gunzip`。

App 侧读 OEM 响应（`ApiClient`）：

```kotlin
const val MAX_COMPRESSED = 4 shl 20      // 4 MiB
const val MAX_DECOMPRESSED = 16 shl 20   // 16 MiB

/** 边解压边计数，超限即拒；不信任 gzip 头里的长度。 */
fun gunzipBounded(compressed: ByteArray): String {
    if (compressed.isEmpty()) throw RpcException(ErrorCode.BAD_REQUEST, "empty upload")
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_DECOMPRESSED) throw RpcException(ErrorCode.BAD_REQUEST, "too large")
            out.write(buffer, 0, read)
        }
    }
    return out.toString(Charsets.UTF_8.name())
}
```

OEM 响应的 JSON 形状用宽松解码（`list`/`dataList`、扁平或 `data` 下、字段别名都认）。条目字段按 OEM
原值写入：缺失取默认值（文本为空、数值为 0），不做范围或格式校验；`md5`/`signature` 为空时目录列写
NULL。条目只在无法成为目录行时跳过：不是对象、没有包名、包名不是 Android 包名、或同包名已有前一条。

条目按两个数组选本机适用的条目，再去重；数组缺失或为空表示不限：

- `devModels`：支持的 `Build.MODEL`，与本机 `Build.MODEL` 整名匹配，忽略大小写；
- `proIds`：支持的产品线，与登录态 `userInfo.grantType` 整值匹配，区分大小写。

上传到 `tekit-daemon` 的 `AppListPayload` 由 daemon 再验一遍：压缩 4 MiB / 解压 16 MiB 上界、
`WireJson` 严格解码（未知字段拒绝）、包名合法且不重复、`keepPackages` 去空去重。任何违规
整包拒绝，`BAD_REQUEST`，不读不写目录。

## 4.6 调用约定

- 没有 boot network 时 App 直接向 origin 发 HTTPS，使用 `Proxy.NO_PROXY`；有 boot network 时走
  私有 passthrough 到 origin。两种情况都不经过设备 rewriter 的 V7 403 路由。
- 探测失败但直连收到 boot rewriter 的 `403 Forbidden` 时，`ApiClient` 会以较短超时重试一次私有
  passthrough；重试仍失败则把原始 403 和 passthrough 错误一起报出，不回退到公共路由。
- 请求固定 `application/x-www-form-urlencoded`；`param` 用紧凑 JSON，`sign`/`timeStamp` 与表单同源。
- 响应可能是 gzip；解压和条数都有上界（4.5）。
- 列表结果不直接落库：App 把归一化后的行 gzip 上传给 `tekit-daemon`，由它按 [02](02-mdmservice.md)
  的写入规则处理；plan 只读，apply 才改目录。
