# 4. OEM MDM API 服务器（鉴权与调用）

需要鉴权的请求都发往 `https://api.changyan.com`。鉴权由三部分组成：header 里的 HMAC、表单里的
`sign`、以及登录态参数。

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

`APP_ID` / `APP_SECRET` / `GROUP_ID` 是 OEM MDM SDK 凭据。缺任一项时不要发出未签名的请求。

## 4.2 表单签名

`param` 是 `TreeMap` 序列化出的紧凑 JSON（自然序、无空格）；签的是拼上 `timeStamp` 后**转小写**的源串：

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

登录态在 `com.iflytek.iflylogin.userdata` 的 `content://…/cylogin.json` asset 里，通过
`openAssetFile` 读取（[01 §1.4](01-provider.md#14-读-provider-里的文件)）。字段与判据：

| 字段 | 含义 |
| --- | --- |
| `userInfo.id` | 用户 id；缺失、空、`"0"` 都算未登录 |
| `userInfo.classInfo[0].schoolId` | 学校 id；缺失即未登录 |
| `userInfo.classInfo[0].id` | 班级 id；缺失即未登录 |
| `userInfo.grantType` | 本机产品线（如 `p_qzk5`）；用于按应用列表条目的 `proIds` 过滤，不影响登录判定 |

不是 JSON、或结构不符，是与“未登录”不同的错误——按协议错误返回，不要吞成未登录。
provider 的数据在 credential-encrypted storage，用户未解锁前不可读。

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

`AppListEntry` 到 `APP_INFO` 写入 key 的映射：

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

## 4.5 响应解码与校验

外部响应与上传内容都不可信：压缩体和解压后的长度都要有界，不能直接 `readBytes()` 再
`gunzip`；声明的 `Content-Length` 也不可信，要边读边计数。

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

OEM 响应的 JSON 形状用宽松解码（`list`/`dataList`、扁平或 `data` 下、字段别名都认）；响应不是 JSON、
没有 `list`/`dataList` 数组、列表为空、或过滤后没有可用条目都按协议错误处理。条目按两个数组选本机
适用的条目，再按包名去重（先过滤，后去重，第一个同包名条目保留）；数组缺失或为空表示不限：

- `devModels`：支持的 `Build.MODEL`，与本机 `Build.MODEL` 整名匹配，忽略大小写；
- `proIds`：支持的产品线，与登录态 `userInfo.grantType` 整值匹配，区分大小写。

字段取值：文本去首尾空白，`signature`/`md5` 转小写；`name` 缺省用包名，其余缺失或数值越界/非有限
取默认（文本空串、数值 0，`rating` 非有限取 0）。包名必须匹配 `[A-Za-z0-9._]{1,255}`；一条只在不是
对象、没有包名、包名不合法或同包名已有前一条时跳过。`signature`/`md5` 为空时目录列写 NULL。
