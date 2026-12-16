# rewriter-runtime

Implementation contract for the device-side rewriter used by the VPN core: TLS termination, route
matching and the JSON rewrites, the local-admin window, policy snapshots and the boundary with the
host boot rewriter.

Code: [`RewriterServer.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/RewriterServer.kt),
[`RewriterPolicy.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/RewriterPolicy.kt),
[`Tls.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/Tls.kt),
[`Relay.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/Relay.kt),
[`Http.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/Http.kt),
[`rules/Rules.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/Rules.kt),
[`rules/RuleTable.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/RuleTable.kt),
[`rules/HidingRewrite.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/HidingRewrite.kt),
[`rules/LoginWayRewrite.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/LoginWayRewrite.kt),
[`rules/JsonBodyRewrite.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/JsonBodyRewrite.kt),
[`rules/MockAssets.kt`](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/MockAssets.kt),
[`vpn/.../TekitVpnService.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt),
[`vpn/.../AndroidMockAssets.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/AndroidMockAssets.kt),
[`vpn/.../LocalAdminController.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/LocalAdminController.kt).
Platform constraints for TLS, sockets and certificates are in
[`primitives/11-rewriter.md`](../primitives/11-rewriter.md); the host tool's own reference is
[boot/README.md](../../boot/README.md).

## Device server

`TekitVpnService` constructs one `RewriterServer` for a core start with the rules table, one
`Certificates` entry (the combined PEM for the route hosts), `RewriterMode.CONNECT` and the default
upstream client. It binds an ephemeral IPv4 loopback port, then tries the same port on `::1`
(optional; IPv4-only if unavailable), and returns the port to the VPN core. The CONNECT authority is
the destination. `RewriterMode.TRANSPARENT` is implemented by the server (destination from the
ClientHello SNI or the Host header) and is not selected by the VPN core.

The VPN core takes the `Rules.hostPatterns` list, renders each pattern to a mihomo rule
(`DOMAIN`, `DOMAIN-SUFFIX` for `*.name`, or `DOMAIN-WILDCARD`), appends the `tekit-rewriter` target
in the native merge and sends the rules in `CoreOverrides.rewriterRules`. The host patterns are
fixed by the route table at core start; a policy switch changes the response, not the host set. The
rewriter's port, certificate, secret and controller point are published in
`VpnState.Running` for the local panel.

Requests are answered in order:

1. HTTP CONNECT or a transparent connection is parsed; a malformed request/response is an HTTP
   error on the client socket.
2. TLS (0x16 first byte) is terminated by a server-mode `SSLSocket`; the certificate is chosen by
   SNI with the first matching host pattern, else the default. The server advertises `http/1.1` with
   ALPN when `SSLParameters.applicationProtocols` exists. Plain HTTP is handled on the same
   connection.
3. `RuleTable.match(host, target)` checks enabled routes in table order: host glob is
   case-insensitive, path glob is case-sensitive, the query string is ignored for matching.
4. `RouteAction` answers local (`Mock`), rejects (`403`), streams upstream (`Passthrough`), runs a
   code handler (`Handler`; null means passthrough), or buffers the origin answer for a rewrite
   (`Rewrite`; null keeps the origin answer).
5. `Upgrade` requests are refused with `502`; hop-by-hop headers are stripped for upstream;
   `421`/`503` origin answers become `500` in the upstream network interceptor. Redirects, proxies
   and connection retries are disabled. Origin failures answer `502`.

Body limits: a rewrite buffers an origin body only up to `HttpLimits.MAX_REWRITE_BODY_BYTES`
(4 MiB); a larger body streams unchanged with the already-read prefix replayed first. JSON rewrites
accept only a non-empty POST answer with HTTP 200, an identity or gzip `Content-Encoding`, a decoded
body within 4 MiB, and a JSON object; a 200 body that is not the expected JSON raises
`UnexpectedOriginResponse` and the origin answer passes through. A body over the limit passes
through. JSON responses from local routes set `application/json;charset=utf-8`.

## Route table

`Rules.create(policy, assets, onCheckServed)` builds the device routes. The policy is read at match
time (each route has an `enabled` closure); the hiding set adds `app.tekit` to the policy's
`hiddenPackages` at request time. The whole table:

| Host | Path | Action | Gate |
| --- | --- | --- | --- |
| `api.changyan.com` | `/mdm/teaManage/getTeaManageData` | Handler: asset `teamanage.json` | `useLocalPolicy` and `localPolicy.teaManage` |
| `api.changyan.com` | `/mdm/getUserStrategyListV4` | Handler: asset `user.json` | `useLocalPolicy` and `localPolicy.userStrategy` |
| `api.changyan.com` | `/mdm/getDevStrategyListV4` | Handler: asset `dev.json` | `useLocalPolicy` and `localPolicy.devStrategy` |
| `api.changyan.com` | `/mdm/site/getLatestWOBSiteListV6` | Handler: asset `wob.json` | `useLocalPolicy` and `localPolicy.wobSite` |
| `api.changyan.com` | `/mdm/site/getAppSiteV1` | Handler: asset `appsite.json` | `useLocalPolicy` and `localPolicy.appSite` |
| `api.changyan.com` | `/mdm/checkCodeV3` | Handler: MDM success JSON; calls `onCheckServed` | `localAdmin` |
| `api.changyan.com` | `/mdm/sendMessageV3` | Mock: MDM success JSON | `localAdmin` |
| `api.changyan.com` | `/mdm/dev/insertViolationRecord` | Mock: MDM success JSON | `blockTelemetry` |
| `api.changyan.com` | `/mdm/uploadViolationV4` | Mock: MDM success JSON | `blockTelemetry` |
| `dcp.changyan.com` | `/dcp-upload/upload` | Mock: `{"code":200,"message":"","data":""}` | `blockTelemetry` |
| `csmp.changyan.cn` | `/admin/v3/log/upload` | Mock: `{"code":0,"message":"success","traceId":"TRACE_ID","data":""}` | `blockTelemetry` |
| `api.changyan.com` | `/mdm/dev/queryApplicationByConditionV7` | Reject: `403 Forbidden` | always |
| `api.changyan.com` | `/mdm/loginWayV3` | Rewrite: force `data.isMessageLogin=1` | always |
| `api.changyan.com` | `/mdm/getHidingApps` | Rewrite: hide set, `HidingStyle.API` | always |
| `xktptapi.changyan.com` | `/mdm/getHidingApps` | Rewrite: hide set, `HidingStyle.XKTPTAPI` | always |
| `xktptapi.changyan.com` | `/smdm/getHidingApps` | Rewrite: hide set, `HidingStyle.XKTPTAPI` | always |

Unmatched requests are passthrough. The MDM success body is
`{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}`. The five
local-policy asset names are `teamanage.json`, `user.json`, `dev.json`, `wob.json` and `appsite.json`;
the APK reads them from `mock/` through `AndroidMockAssets`. Missing assets make `AndroidMockAssets`
throw at construction, so a missing packaged body fails the core start. The reference policy bodies
are under [`docs/primitives/rules/`](../primitives/rules) (`teamanage.json`, `user.json`, `dev.json`,
`wob.json`, `appsite.json`); the fixed MDM/DCP/CSMP success bodies are in `Rules.kt`.

The local-admin window (`LocalAdminController`, 5 minutes) is activated before the App opens the OEM
MDM admin login. The `checkCodeV3` handler calls `onCheckServed`, closing the window; the `sendMessageV3`
route is guarded by the same flag. The VPN service closes the window at stop and adds the flag to
each policy snapshot.

### Hiding rewrite

`HidingRewrite.rewrite` handles a POST 200 JSON object with a `data` array (the payload `status`
must be `"200"` when present). It finds the group with the highest numeric `level` and merges the
hide set (`app.tekit` plus the policy's hidden packages) into its `appHide` array: an existing
entry for a package has `hidingFlag` set to `1`; a missing package is added with `appName:""`,
`hidingFlag:1`, `packageName` and, for `HidingStyle.API`, `class:
com.iflytek.edu.mdm.model.AppHide`. An empty `data` becomes one group at level `0` with the class
`com.iflytek.edu.mdm.model.AppHideModel` for the API style; the xktptapi style omits `class`.
Entries without a numeric level are skipped; no numeric group or no change yields no rewrite. The
hide set is trimmed, blanks dropped and de-duplicated. Other origin JSON shapes raise
`UnexpectedOriginResponse` and pass through.

### Login-way rewrite

`LoginWayRewrite` sets `data.isMessageLogin = 1`. A missing or null `data` becomes
`{"isMessageLogin":1}`; an object `data` is copied with the field set; any other `data` type leaves
the answer unchanged. The payload `status` is not consulted.

## Policy snapshot and assets

`RewriterPolicy` fields: `blockTelemetry`, `useLocalPolicy`, `localPolicy: LocalPolicy`,
`hiddenPackages: List<String>`, `localAdmin: Boolean`. `LocalPolicy` has the five switches
(`teaManage`, `userStrategy`, `devStrategy`, `wobSite`, `appSite`). The VPN service builds the policy
per request from `VpnStateSource.current()?.toPolicy()` plus the current `localAdmin` flag. The App
publishes `VpnConfig` from `AppState` and process-local pending installs; the rewriter never reads
App state or files.

The rewriter's host patterns are also the mihomo interception set. The pure renderer is
`MihomoRules.render`; the native merge appends `,tekit-rewriter`. `findProcess` is a mihomo switch,
not a rewriter route.

## Host rewriter boundary

The host boot rewriter is a separate Node.js process in `boot/rewriter/`; its config, listeners,
route toggles, private status/passthrough API and tests are documented in
[boot/README.md](../../boot/README.md). The device rewriter and the host rewriter share the
`api.changyan.com` TLS identity through the same combined PEM and the same path definitions in
`Endpoints`; the host serves the private port and the V7 passthrough that the device App uses. The
device rewriter does not serve the private boot paths.

`BootNetworkProbe` reads the host's private status URL over TLS with the combined PEM pinned;
`BootNetworkRelay` sends the App's signed V7 request to the host's private passthrough. `ApiClient`
uses the relay when the probe is available and falls back to direct HTTPS when the status probe is
absent; a public-listener `403` from the other path triggers a relay attempt with a separate
timeout. A failed passthrough is not retried through the public route. The App's response is bounded
(4 MiB compressed, 16 MiB decompressed; the relay frame is 32 MiB); the signed request uses the
App's MDM credentials from `BuildConfig` (see [release.md](release.md)).

## Upgrade notes

- The rewriter route table is code. Adding a route adds a host to `Rules.hostPatterns`; the VPN core
  must start (or reload) with the new rule set to intercept that host. The `Rules` object and the
  host boot route table are separate implementations and are changed together when the OEM API
  contract changes.
- The TLS certificate and key come from the compiled `DEFAULT_REWRITER_PEM`; neither the device
  server nor the host can serve HTTPS without it. `release.md` stages the same PEM into the package.
- Rewrite handlers accept only POST 200 identity/gzip bodies up to 4 MiB and JSON object roots; a
  larger or different answer passes through unchanged. A rewrite handler that returns null means
  passthrough, and a thrown handler failure is logged while the origin answer passes through.
- The hiding rewrite chooses the highest numeric `level`; a new group or level schema needs the
  helper updated. The class names `AppHide`/`AppHideModel` and the API/xktptapi difference are part
  of the OEM contract.
- Local-policy asset names are the filenames in the APK's `mock/` assets and must match
  `Rules.assetNames`; the host rewriter embeds its own generated mock bodies. The reference policy
  bodies live under `primitives/rules/`.
- The local-admin window is process state, not persisted; a new login flow must activate it before
  opening the OEM page and the check-code callback ends it.
- Regenerating the mihomo host rules is only done at core start/reload. A route-table change without
  a service restart leaves the interception set from the core start in the native kernel.

## Code paths

| Path | Role |
| --- | --- |
| `rewriter/.../RewriterServer.kt` | CONNECT/transparent HTTP server, TLS layer, upstream, limits |
| `rewriter/.../Tls.kt` | PEM certificate parsing, SNI selection, TLS layering, ALPN |
| `rewriter/.../Relay.kt`, `Http.kt`, `Glob.kt` | Request conversion, parsing, limits, globs |
| `rewriter/.../RewriterPolicy.kt` | Policy snapshot DTO |
| `rewriter/.../rules/Rules.kt`, `RuleTable.kt` | Route table and matching |
| `rewriter/.../rules/HidingRewrite.kt`, `LoginWayRewrite.kt`, `JsonBodyRewrite.kt` | JSON rewrites |
| `rewriter/.../rules/MockAssets.kt` | Asset interface |
| `vpn/.../AndroidMockAssets.kt`, `vpn/.../LocalAdminController.kt`, `vpn/.../MihomoRules.kt` | Device wiring |
| `app/.../BootNetworkProbe.kt`, `BootNetworkRelay.kt`, `ApiClient.kt`, `MdmApi.kt` | Boot-network client and OEM API |
| `boot/rewriter/*` | Host rewriter (see `boot/README.md`) |
