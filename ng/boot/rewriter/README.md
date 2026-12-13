# tekit boot rewriter

Host-side HTTP/HTTPS rewriter for the OEM MDM cloud API. It answers the boot
mocks, rejects the application-list query, and forwards every other request to
its origin. Pure Node.js (>= 20), CommonJS, no third-party dependencies.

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

On startup it logs the config path and both listen addresses. `SIGINT` and
`SIGTERM` close the listeners; idle connections close immediately and active
connections are cut after a 3 s grace period.

## Configuration

```json
{
  "listen": { "httpPort": 80, "httpsPort": 443 },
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
| `listen.httpsPort` | HTTPS port, default `443`; `null` disables the HTTPS listener. At least one listener must be enabled. |
| `cert` | Combined PEM with the private key and certificate chain, used as both `key` and `cert` for HTTPS. Defaults to `../../develop/release/cert/iflytek.pem` in the source tree and `../../cert/iflytek.pem` in the package. |
| `mocks` | Per-route booleans. Omitted routes default to `true`; `false` sends that request upstream. |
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
| `api.changyan.com` | `/mdm/dev/queryApplicationByConditionV7` | `403 Forbidden` | `queryApplication` |
| `api.changyan.com` | `/mdm/teaManage/getTeaManageData` | `mock/teamanage.json` | `teaManage` |
| `api.changyan.com` | `/mdm/getUserStrategyListV4` | `mock/user.json` | `userStrategy` |
| `api.changyan.com` | `/mdm/getDevStrategyListV4` | `mock/dev.json` | `devStrategy` |
| `api.changyan.com` | `/mdm/site/getLatestWOBSiteListV6` | `mock/wob.json` | `wobSite` |
| `api.changyan.com` | `/mdm/site/getAppSiteV1` | `mock/appsite.json` | `appSite` |
| `dcp.changyan.com` | `/dcp-upload/upload` | `{"code":200,"message":"","data":""}` | `dcpUpload` |

The empty MDM body is
`{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}`.
The MDM inline answers keep the legacy `application/json; charset=utf-8`
content type; the five embedded mocks answer `application/json;charset=utf-8`.

## Upstream forwarding

Every request that matches no route is forwarded to its origin. There is no host
allowlist: all hosts are forwarded, which keeps non-MDM traffic working when the
boot network redirects all device DNS. The origin transport mirrors the
intercepted request: the HTTPS listener forwards over HTTPS (default port 443)
and the HTTP listener over HTTP (default port 80). The method, headers and body
are preserved while hop-by-hop headers are stripped, and the origin response is
streamed back. Errors and a 30 s origin timeout answer `502 Bad Gateway`; the
error detail is logged, not returned.

## HTTPS

The HTTPS listener serves HTTP/1.1 using the combined PEM. Every SNI name selects
the same default certificate context. TLS verification of origins is on.

## Not implemented

The rewriter exposes only the mock/reject and upstream listeners. It has no
private status endpoint and no WebSocket passthrough; the boot flow has no
consumer for them. HTTP upgrade requests are not proxied.

## Tests

From the source tree's `boot/`:

```powershell
node scripts/build-mocks.js
node --test
```

`npm test` from this directory runs the same build step before `node --test`.
The tests bind port 0 only. They cover config strictness and defaults, BOM
tolerance, route matching and toggles, embedded mock bodies, the HTTP/HTTPS
listeners, certificate loading, and upstream forwarding (including a local
origin, HTTPS origin, timeout, and connection failure).
