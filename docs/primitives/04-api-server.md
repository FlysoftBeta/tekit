# 4. API server（鉴权与调用）

需要鉴权的请求都发往 `https://api.changyan.com`。没有 boot network 时由 App 直接用平台 TLS 发到
origin：不走设备 rewriter、不走 loopback，也没有本地 MITM。检测到 boot network 时，请求走 boot
主机的私有 `POST /…/passthrough`（同一张 rewriter 证书、App 端 pin），由 boot 主机转发到 origin，
避开公共 listener 对 V7 的固定 403；响应由 App 按 4.5 解码。设备侧 rewriter 只处理 OEM SDK 自己
发出的那些路由（见 [08](08-rules.md)）。转发帧与 status 探测的契约见
[contracts.md](../contracts.md#boot-network-passthrough)。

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
    if (!login.loggedIn) throw RpcException(ErrorCode.BAD_REQUEST, "OEM 登录态不可用")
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
    if (APP_ID.isBlank() || APP_SECRET.isBlank() || GROUP_ID.isBlank()) {
        throw RpcException(ErrorCode.INTERNAL, "OEM MDM SDK 凭据未配置")
    }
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
这个 provider：它调用 `ifly.login`，由 `tekit-daemon`（uid 1000，`android` attribution，provider
固定以主用户 0 打开）每次现读，不缓存（切账号立刻可见）。字段与判据：

| 字段 | 含义 |
| --- | --- |
| `userInfo.id` | 用户 id；缺失、空、`"0"` 都算未登录 |
| `userInfo.classInfo[0].schoolId` | 学校 id；缺失即未登录 |
| `userInfo.classInfo[0].id` | 班级 id；缺失即未登录 |
| `userInfo.grantType` | 本机产品线（如 `p_qzk5`）；用于按应用列表条目的 `proIds` 过滤，不影响登录判定 |

不是 JSON、或结构不符，是与“未登录”不同的错误——报 `PROTOCOL`，不要吞成未登录。

```kotlin
fun parseLoginState(payload: String): IflyLoginState {
    val root = try {
        LOGIN_JSON.parseToJsonElement(payload)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.PROTOCOL, "the login payload is not JSON", failure)
    }
    val userInfo = objectOrNull(objectOrNull(root, "the login payload")?.get("userInfo"), "userInfo")
    val classInfo = firstObject(userInfo?.get("classInfo"), "userInfo.classInfo")
    val userId = identifier(userInfo?.get("id"), "userInfo.id")
    val schoolId = identifier(classInfo?.get("schoolId"), "userInfo.classInfo[0].schoolId")
    val classId = identifier(classInfo?.get("id"), "userInfo.classInfo[0].id")
    val grantType = identifier(userInfo?.get("grantType"), "userInfo.grantType")
    if (userId.isEmpty() || userId == "0" || schoolId.isEmpty() || classId.isEmpty()) {
        return IflyLoginState()
    }
    return IflyLoginState(userId = userId, schoolId = schoolId, classId = classId, grantType = grantType)
}

private val LOGIN_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

/** 非对象 / 非数组 / 非标量都按 PROTOCOL。 */
private fun objectOrNull(value: JsonElement?, path: String): JsonObject? = when (value) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON object")
}

private fun firstObject(value: JsonElement?, path: String): JsonObject? = when (value) {
    null, JsonNull -> null
    is JsonArray -> objectOrNull(value.firstOrNull(), "$path[0]")
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON array")
}

private fun identifier(value: JsonElement?, path: String): String = when (value) {
    null, JsonNull -> ""
    is JsonPrimitive -> value.content.trim()
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a string or number")
}
```

登录态不缓存，每次用都重新调用 `ifly.login`；App 不注册 content observer。
provider 的数据在 credential-encrypted storage，`tekit-daemon` 只在用户解锁后读。payload 读取上限
1 MiB，超过报 `PROTOCOL`；读流失败报 `IO_ERROR`；文件不合法按错误返回，不显示成未登录。文件开头
的 UTF-8 BOM 会被去掉。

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

App 用 `ApiClient` 发请求（无 boot network 时直连 origin，有则走私有 passthrough，见 4.6）；
`instanceFollowRedirects = false`，非 2xx 映射成 `UNAVAILABLE`（5xx/408/429）或 `INTERNAL`。解码出的
`AppListEntry` 列表由 App 归一化后上传给 `tekit-daemon`，由它按 [02](02-mdmservice.md) 的规则写
`APP_INFO`；上传体是 gzip 过的 JSON：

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

`keepPackages` 是即使不在 `dataList` 里也不删的包；它的组成、删除候选与 review 规则由
[architecture.md](../architecture.md#mdm-catalogue-and-application-list) 和
[contracts.md](../contracts.md#method-table) 定义。daemon 只执行 App 选中的 `(package, change)`。

## 4.5 响应解码与校验

上传/响应都可能来自另一个进程或外部服务，不可信；压缩体和解压后的长度都要有界，不能直接
`readBytes()` 再 `gunzip`。App 侧 `ApiClient` 与 daemon 侧 `AppListCodec` 用同样的上界（压缩 4 MiB /
解压 16 MiB），但错误码不同。

App 侧读 OEM 响应（`ApiClient.readBody`）：按 `Content-Encoding: gzip` 判断，先读压缩体（≤4 MiB），
再解压（≤16 MiB）；超限或坏 gzip 报 `INTERNAL`，读流失败报 `UNAVAILABLE`。

```kotlin
const val MAX_COMPRESSED_BYTES = 4 shl 20      // 4 MiB
const val MAX_DECOMPRESSED_BYTES = 16 shl 20   // 16 MiB

fun readBody(connection: HttpsURLConnection): String {
    val declared = connection.contentLengthLong
    if (declared > MAX_COMPRESSED_BYTES) {
        throw RpcException(ErrorCode.INTERNAL, "OEM 响应声明的长度 $declared 超限")
    }
    val gzip = connection.getHeaderField("Content-Encoding")
        ?.split(',')?.any { it.trim().equals("gzip", ignoreCase = true) } == true
    return try {
        connection.inputStream.use { stream ->
            if (gzip) {
                decompressBounded(readBounded(stream, MAX_COMPRESSED_BYTES, "OEM 压缩响应"))
            } else {
                String(readBounded(stream, MAX_COMPRESSED_BYTES, "OEM 响应"), Charsets.UTF_8)
            }
        }
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "读取 OEM 响应失败", failure)
    }
}

/** 边读边计数，不信任声明的长度。 */
fun readBounded(input: InputStream, limit: Int, what: String): ByteArray = try {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) throw RpcException(ErrorCode.INTERNAL, "$what 超过 $limit 字节")
        out.write(buffer, 0, read)
    }
    out.toByteArray()
} catch (failure: IOException) {
    throw RpcException(ErrorCode.UNAVAILABLE, "读取 OEM 响应失败", failure)
}

fun decompressBounded(compressed: ByteArray): String = try {
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_DECOMPRESSED_BYTES) {
                throw RpcException(ErrorCode.INTERNAL, "OEM 响应解压后超过 16 MiB")
            }
            out.write(buffer, 0, read)
        }
    }
    out.toString(Charsets.UTF_8.name())
} catch (failure: IOException) {
    throw RpcException(ErrorCode.INTERNAL, "OEM 响应不是有效的 gzip", failure)
}
```

经 boot network passthrough 时，`BootNetworkRelay` 的请求/响应帧也有 32 MiB 上限，解压以 16 MiB
为界；转发帧与上限的契约见 [contracts.md](../contracts.md#boot-network-passthrough)。

daemon 收 App 的 `AppListPayload`（`AppListCodec`）：从 fd 读压缩体（≤4 MiB）、解压（≤16 MiB）；
空、坏 gzip、超限、`WireJson` 解码失败都报 `BAD_REQUEST`，读流失败报 `IO_ERROR`，整包拒绝，不读不
写目录。`WireJson` 严格（未知字段拒绝）。`AppListValidation` 再检查：`dataList` 包名匹配
`[A-Za-z0-9._]{1,255}` 且不重复；`keepPackages` 去空、去重并同样校验包名。

```kotlin
private fun decompress(compressed: ByteArray): String {
    if (compressed.isEmpty()) throw RpcException(ErrorCode.BAD_REQUEST, "the upload is empty")
    val out = ByteArrayOutputStream()
    try {
        GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw RpcException(ErrorCode.BAD_REQUEST, "too large")
                }
                out.write(buffer, 0, read)
            }
        }
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "the upload is not valid gzip", failure)
    }
    return out.toString(Charsets.UTF_8.name())
}
```

OEM 响应的 JSON 形状用宽松解码（`list`/`dataList`、扁平或 `data` 下、字段别名都认）；响应不是 JSON、
没有 `list`/`dataList` 数组、列表为空、或过滤后没有可用条目都报 `PROTOCOL`。条目按两个数组选本机
适用的条目，再按包名去重（先过滤，后去重，第一个同包名条目保留）；数组缺失或为空表示不限：

- `devModels`：支持的 `Build.MODEL`，与本机 `Build.MODEL` 整名匹配，忽略大小写；
- `proIds`：支持的产品线，与登录态 `userInfo.grantType` 整值匹配，区分大小写。

字段取值：文本去首尾空白，`signature`/`md5` 转小写；`name` 缺省用包名，其余缺失或数值越界/非有限
取默认（文本空串、数值 0，`rating` 非有限取 0）。包名必须匹配 `[A-Za-z0-9._]{1,255}`；一条只在不是
对象、没有包名、包名不合法或同包名已有前一条时跳过。`signature`/`md5` 为空时目录列写 NULL。

## 4.6 调用约定

- 没有 boot network 时 App 直接向 origin 发 HTTPS（`Proxy.NO_PROXY`）；有 boot network 时走私有
  passthrough 到 origin。两条路径都不经过设备 rewriter 的 V7 403 路由；探测、重试与失败上报见
  [architecture.md](../architecture.md#mdm-catalogue-and-application-list) 与
  [contracts.md](../contracts.md#boot-network-passthrough)。
- 请求固定 `application/x-www-form-urlencoded`；`param` 用紧凑 JSON，`sign`/`timeStamp` 与表单同源。
- 响应可能是 gzip；解压和长度上界见 4.5。
- 列表结果不直接落库：App 把归一化后的行 gzip 上传给 `tekit-daemon`，由它按 [02](02-mdmservice.md)
  的写入规则处理；plan 只读，apply 才改目录（方法表见 [contracts.md](../contracts.md#method-table)）。
