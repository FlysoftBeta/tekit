# OkHttp

App 与 `mitm` 使用的 OkHttp 是仓库内的修改版本：`android/okhttp`。源码取自
[lysine-dev/okhttp](https://github.com/lysine-dev/okhttp) 的 `parent-5.5.1`（commit `be5151a`），
只引入 `okhttp` 库与 `okhttp-idna-mapping-table` 生成器，samples、测试和 build-logic 不引入。

## 修改

OkHttp 5.5.1 在 `ConnectPlan.connectTls` 中用 `CertificateBlocklist` 拒绝包含 CVE-2026-111943
涉及的 8 张证书的连接（[issue #9813](https://github.com/lysine-dev/okhttp/issues/9813)）。
本仓库的版本不做该检验：

- 源码中没有 `okhttp3/internal/tls/CertificateBlocklist.kt`；
- `ConnectPlan` 只做主机名校验和 `CertificatePinner` 校验。

`HttpUrl.Builder` 的 `removeAllQueryParameters` 与 `removeAllEncodedQueryParameters` 是表达式体里带
`return this` 的函数，Kotlin 2.5 起必须声明返回类型，这两个函数补了 `: Builder`，行为不变。

回归测试 `android/okhttp/src/jvmTest/kotlin/okhttp3/CompromisedCertificateTest.kt` 用其中一张
中间证书（公钥 SHA-256 `63ecefee431d49523bc1136c4e72d0206a477086caf606cd5cf025686c109cf8`）
建立 TLS 服务端，断言请求可达。

## 结构

- `src/commonJvmAndroid`、`src/jvmMain`、`src/androidMain`：与上游一致的 source set 布局；
- `src/androidMain/AndroidManifest.xml` 注册 `androidx.startup` 的 `PlatformInitializer`；
- `idna/`：`:okhttp-idna-mapping-table`，构建期生成 `IdnaMappingTableInstance.kt`；
- `gradle/libs.versions.toml`：该库自己的依赖版本，注册为 `okhttpLibs`，与 App 的 `libs` 分离；
- `:okhttp` 是 Kotlin Multiplatform 模块：`:app` 取 Android variant，`:mitm` 的编译与 JVM 单测取
  JVM variant；`:mitm` 用 `api(project(":okhttp"))` 把 OkHttp 类型暴露给 `:vpn`。

## 升级

1. 用新 tag 覆盖 `src/commonJvmAndroid`、`src/jvmMain`、`src/androidMain` 与 `idna/src`，重新删除
   `CertificateBlocklist.kt` 和 `ConnectPlan` 中的检查，上游仍未声明返回类型时重新给 `HttpUrl.Builder` 的两个函数补上；
2. 更新 `android/okhttp/gradle/libs.versions.toml` 的 `okhttp`、`okio` 等版本，以及根
   `android/gradle/libs.versions.toml` 中 `mockwebserver3` 用的 `okhttp` 版本；
3. 在 `android/` 下运行：

```bash
./gradlew :okhttp:jvmTest :mitm:test :daemon:testDebugUnitTest :app:assembleDebug
```
