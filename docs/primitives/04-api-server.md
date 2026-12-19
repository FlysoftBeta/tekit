# 4. OEM MDM API 服务器（鉴权与调用）

应用列表接口接收一个表单 POST。登录态提供用户、学校和班级参数。请求头和表单各自带签名，并共享同一毫秒时间戳。

## 4.1 鉴权头

需要鉴权的 OEM MDM SDK 请求使用 `https://api.changyan.com`。`APP_ID`、`APP_SECRET` 和 `GROUP_ID` 是 SDK 凭据，三项配齐后才能发送请求。

| 请求头 | 值 |
| --- | --- |
| `S-Auth-Nonce` | 每次请求生成的新 UUID |
| `S-Auth-Version` | `1` |
| `S-Auth-Timestamp` | 毫秒时间戳，与表单 `timeStamp` 相同 |
| `S-Auth-GroupId` | `GROUP_ID` |
| `S-Auth-AppId` | `APP_ID` |
| `S-Auth-Stage` | `RELEASE` |
| `S-Auth-Signature` | HMAC-SHA256 签名的标准 Base64 编码 |
| `User-Agent` | `ShieldAndroidSDK` |
| `S-SDK-Version` | `1.0.6` |
| `Content-Type` | `application/x-www-form-urlencoded` |

`path` 是以 `/` 开头的接口路径。用 `APP_SECRET` 作为 HMAC 密钥，对 `path|nonce|timestamp|appId` 的 UTF-8 字节签名。

## 4.2 表单签名

`param` 是按键自然排序的紧凑 JSON。表单中的 `param` 对原始 JSON 做 UTF-8 URL 编码，计算 `sign` 时则将
`param=<json>&timeStamp=<毫秒时间戳>` 整串转为小写。

```kotlin
data class Request(val path: String, val headers: List<Pair<String, String>>, val body: ByteArray)
data class LoginState(val userId: String, val schoolId: String, val classId: String, val grantType: String)

fun applicationList(login: LoginState): Request {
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

fun form(path: String, params: TreeMap<String, String>): Request {
    if (APP_ID.isBlank() || APP_SECRET.isBlank() || GROUP_ID.isBlank()) {
        throw IllegalStateException("OEM MDM SDK 凭据未配置")
    }
    val timestamp = System.currentTimeMillis().toString()
    val json = params.toJson()                                  // TreeMap 自然序、无空格
    // 签的是小写化源串，不是发送的 JSON
    val source = "param=$json&timeStamp=$timestamp".lowercase(Locale.ROOT)
    val salt = newSalt()
    val sign = interleave(md5Hex((source + salt).toByteArray()), salt)   // 48 字符
    val body = "param=${URLEncoder.encode(json, "UTF-8")}&sign=$sign&timeStamp=$timestamp"
    val nonce = UUID.randomUUID().toString()
    return Request(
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

登录态 asset 的 URI 是 `content://com.iflytek.iflylogin.userdata/cylogin.json`，通过 [openAssetFile](01-provider.md#14-读-provider-里的文件) 读取。数据位于凭据加密存储，用户解锁后可读。

| JSON 路径 | 语义 |
| --- | --- |
| `userInfo.id` | 用户 ID。缺失、空文本或 `"0"` 表示未登录。 |
| `userInfo.classInfo[0].schoolId` | 学校 ID。缺失表示未登录。 |
| `userInfo.classInfo[0].id` | 班级 ID。缺失表示未登录。 |
| `userInfo.grantType` | 设备产品线，例如 `p_qzk5`，用于匹配条目的 `proIds`。 |

用户、学校和班级三个 ID 决定登录判据。非法 JSON 或结构不符按协议错误处理。

## 4.4 一个需要鉴权的接口：应用列表

```http
POST /mdm/dev/queryApplicationByConditionV7
```

| `param` 键 | 字符串值 |
| --- | --- |
| `classId` | 登录态的班级 ID |
| `devId` | `Build.MODEL` |
| `platformId` | `563542604814225408` |
| `schoolId` | 登录态的学校 ID |
| `serviceDueFlag` | `0` |
| `userId` | 登录态的用户 ID，仅在能解析为正 `Long` 时传入 |

条目写入 [APP_INFO](02-mdmservice.md) 时使用以下键。

| `AppListEntry` 字段 | `APP_INFO` 写入键 |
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

## 4.5 响应解码与校验

外部响应与上传内容均需分别限制压缩体和解压后内容的长度。实际读取的字节数决定是否超限，`Content-Length` 只描述发送方声明的长度。

```kotlin
fun readBounded(input: InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) throw IllegalStateException("input exceeds $limit bytes")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

fun decompressBounded(compressed: ByteArray, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IllegalStateException("decompressed input exceeds $limit bytes")
            out.write(buffer, 0, read)
        }
    }
    return out.toByteArray()
}
```

响应接受顶层或 `data` 下的 `list`、`dataList` 数组。非法 JSON、缺少列表数组、列表为空或筛选后没有可用条目均为协议错误。

| 适用字段 | 匹配方式 |
| --- | --- |
| `devModels` | 与 `Build.MODEL` 整值匹配，忽略大小写 |
| `proIds` | 与登录态 `userInfo.grantType` 整值匹配，区分大小写 |

筛选字段缺失或为空数组时，该维度不限。筛选适用条目后按包名去重，保留第一个有效条目。条目必须为对象，包名必须存在且匹配 `[A-Za-z0-9._]{1,255}`。

解码允许字段别名。文本去除首尾空白，`signature` 和 `md5` 转小写。名称缺省时取包名，其余缺省文本取空串。缺失、越界或非有限数值取 `0`。空的 `signature` 或 `md5` 写入目录时对应列取 `NULL`。
