# tekit boot rewriter

Host-side HTTP/HTTPS rewriter for the OEM MDM cloud API. It answers the boot
mocks, rejects the application-list query, forwards every other request to its
origin, and serves the private Boot Network status document over TLS. Pure
Node.js (>= 20), CommonJS, no third-party dependencies.

## Build the embedded mocks

The five `mock/*.json` bodies are compiled into `mock.data.js`; the rewriter has
no runtime mock directory and no configuration field for one. Regenerate the
module after changing `mock/`:

```powershell
cd boot
node scripts/build-mocks.js
```

`mock.data.js` is part of the rewriter directory and is included in the release
package as-is. The build step must run before packaging when `mock/` changed.

## Run

From `boot/` in the source tree, or `boot/` in a release package:

```powershell
node rewriter/index.js --config config.example/rewriter.json
```

Without `--config`, the rewriter looks for `boot/config/rewriter.json` relative to
the working directory, the boot directory and the project root. The certificate
path and any other relative path are resolved against the config directory first,
then the working directory, then the project root.

On startup it logs the config path and each enabled listen address. `SIGINT` and
`SIGTERM` close the listeners; idle connections close immediately and active
connections are cut after a 3 s grace period.

## Configuration

```json
{
  "listen": { "httpPort": 80, "httpsPort": 443, "privatePort": 44752 },
  "cert": "../../develop/release/cert/iflytek.pem",
  "mocks": { "sendMessage": true },
  "upstream": true
}
```

The source example reads the gitignored combined PEM at `develop/release/cert/iflytek.pem` through
that relative path. The packaging step rewrites it to `../../cert/iflytek.pem`, the package-local
`cert/iflytek.pem` relative to `boot/config/`. The APK embeds the same PEM for the device rewriter.

| Field | Meaning |
| --- | --- |
| `listen.httpPort` | HTTP port, default `80`; `null` disables the HTTP listener. |
| `listen.httpsPort` | HTTPS port, default `443`; `null` disables the HTTPS listener. |
| `listen.privatePort` | Private TLS port for the Boot Network status and passthrough API, default `44752`; `null` disables the private listener. At least one of the three listeners must be enabled. |
| `cert` | Combined PEM with the private key and certificate chain, used as both `key` and `cert` for HTTPS and the private listener. Defaults to `../../develop/release/cert/iflytek.pem` in the source tree and `../../cert/iflytek.pem` in the package. Required when `httpsPort` or `privatePort` is enabled. |
| `mocks` | Per-route booleans. Omitted routes default to `true`; `false` makes the route unmatched, so the request goes upstream or answers `404 Not Found` when `upstream` is `false`. |
| `upstream` | Default `true`. When `false`, an unmatched request answers `404 Not Found` instead of going to its origin. |

Unknown top-level fields, unknown `listen` fields, unknown mock names, and wrong
types are rejected with a `config:` error. UTF-8 BOM is tolerated. Port `0` binds
an ephemeral port, which the tests use instead of 80/443.

The certificate loader rejects a missing file, an empty file, a PEM without both
a private key and a certificate, and a PEM that Node cannot parse; all errors
start with `cert:`.

## Routes

Matching is case-insensitive host + exact path, ignoring the query string. The
first matching route wins. A route whose toggle is `false` does not match.

| Host | Path | Action | Toggle |
| --- | --- | --- | --- |
| `api.changyan.com` | `/mdm/sendMessageV3` | empty MDM success JSON | `sendMessage` |
| `api.changyan.com` | `/mdm/checkCodeV3` | empty MDM success JSON | `checkCode` |
| `api.changyan.com` | `/mdm/dev/insertViolationRecord` | empty MDM success JSON | `insertViolationRecord` |
| `api.changyan.com` | `/mdm/uploadViolationV4` | empty MDM success JSON | `uploadViolation` |
| `api.changyan.com` | `/tablet/v2/device/metricReport` | `{"code":200,"msg":"success","data":"{\"batchResult\":\"OK\",\"groups\":[]}"}` | `metricReport` |
| `api.changyan.com` | `/mdm/dev/queryApplicationByConditionV7` | `403 Forbidden` | `queryApplication` |
| `api.changyan.com` | `/mdm/loginWayV3` | Rewrite the origin answer to set `data.isMessageLogin=1` | `loginWay` |
| `api.changyan.com` | `/mdm/teaManage/getTeaManageData` | `mock/teamanage.json` | `teaManage` |
| `api.changyan.com` | `/mdm/getUserStrategyListV4` | `mock/user.json` | `userStrategy` |
| `api.changyan.com` | `/mdm/getDevStrategyListV4` | `mock/dev.json` | `devStrategy` |
| `api.changyan.com` | `/mdm/site/getLatestWOBSiteListV6` | `mock/wob.json` | `wobSite` |
| `api.changyan.com` | `/mdm/site/getAppSiteV1` | `mock/appsite.json` | `appSite` |
| `dcp.changyan.com` | `/dcp-upload/upload` | `{"code":200,"message":"","data":""}` | `dcpUpload` |
| `csmp.changyan.cn` | `/admin/v3/log/upload` | `{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` | `csmpUpload` |

The empty MDM body is
`{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}`.
The MDM and dcp inline answers use `application/json; charset=utf-8` (with a space); the csmp
upload, the metric report and the five embedded mocks answer `application/json;charset=utf-8`.

The `loginWay` route matches any method; only a POST answer with HTTP 200, an
identity/gzip body of at most 4 MiB and a JSON object is changed. It sets
`data.isMessageLogin` to the number `1`, adding the field when absent and
creating `{"isMessageLogin":1}` when `data` is missing or null; other answers
pass through unchanged. The payload `status` field is not consulted. With
`upstream: false` the route answers `404 Not Found` instead of contacting the
origin.

## Upstream forwarding

Every request that matches no route is forwarded to its origin. There is no host
allowlist: all hosts are forwarded, which keeps non-MDM traffic working when the
boot network redirects all device DNS. The origin transport mirrors the
intercepted request: the HTTPS listener forwards over HTTPS (default port 443)
and the HTTP listener over HTTP (default port 80). The method, headers and body
are preserved while hop-by-hop headers are stripped, and the origin response is
streamed back. A matched rewrite route buffers only the POST origin answer up to
the 4 MiB rewrite limit, replaces the body, drops `Content-Encoding` and
`Content-Length`, and supplies `application/json;charset=utf-8` when the answer
has no `Content-Type`; a larger answer streams through unchanged. Errors and a
30 s origin timeout answer `502 Bad Gateway`; the error detail is logged, not
returned.

## HTTPS

The HTTPS listener serves HTTP/1.1 using the combined PEM. Every SNI name selects
the same default certificate context. TLS verification of origins is on.

## Private API

The private listener serves HTTP/1.1 over TLS with the same combined PEM and
default SNI context as HTTPS. It answers every request itself: the private paths
do not match a mock route and are never forwarded upstream except through the
explicit passthrough frame.

| Method | Path | Response |
| --- | --- | --- |
| `GET` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` | `200`, `application/json;charset=utf-8`, body `{"network":"tekit","role":"boot","version":1}` |
| `POST` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` | `200`, `application/json;charset=utf-8`, a `{status, headers, bodyBase64}` document |
| other | a private path | `405 Method Not Allowed` |
| any | every other path | `404 Not Found` |

The device App pins the rewriter certificate and reads the status document to
prove that it reaches the boot network. When it does, the signed V7 request is
sent to the passthrough path instead of the public listener; the frame names
`https://api.changyan.com` and one `POST` request, and the boot host forwards it
over verified HTTPS. The public `queryApplication` route stays 403 for every
other client, including the OEM client. The passthrough request body is capped
at 8 MiB and the returned origin body at 16 MiB.

The passthrough frame is:

```json
{
  "method": "POST",
  "url": "https://api.changyan.com/mdm/dev/queryApplicationByConditionV7",
  "headers": [["S-Auth-Nonce", "..."], ["Content-Type", "application/x-www-form-urlencoded"]],
  "bodyBase64": "..."
}
```

## Tests

From the source tree's `boot/`:

```powershell
node scripts/build-mocks.js
node --test
```

`npm test` from this directory runs the same build step before `node --test`.
The tests bind port 0 only. They cover config strictness and defaults, BOM
tolerance, route matching and toggles, embedded mock bodies, response rewrites,
the HTTP/HTTPS listeners, the private API (status and passthrough), certificate
loading, and upstream forwarding (including a local origin, HTTPS origin,
timeout, and connection failure).
