# 发布

发布归档把签名 APK、主机工具、重写器证书、说明和校验文件装在同一个包里。APK 与 Daemon 共享版本身份，归档同时服务首次安装和安装更新。

```mermaid
flowchart LR
  inputs["签名材料、证书和构建配置"] --> build["构建签名 APK"]
  build --> verify["核对签名与内置证书材料"]
  verify --> package["打包并校验整包与分卷"]
  package --> assets["可分发产物"]
  request["用户明确要求上传"] --> publish["发布资产"]
  assets --> publish
  publish --> github["GitHub 收录整包及校验"]
  publish --> gitee["Gitee 收录分卷及校验和说明"]
```

> 构想 → Intent：用同一版本的发布包交付 APK 与主机工具，并由用户分别决定构建、改版本和上传。

## 构建与校验

从项目根目录构建 APK，核对 APK 签名与配置的签名身份、包内重写器材料和主机重写器数据，然后生成可验证的归档和 Gitee 分卷。重写器证书是供设备与主机共同使用的私有输入，按发布格式随包提供。APK 签名密钥及其配置、OEM SDK 配置在构建端使用。签名、材料或归档结构不符时中止打包。

如需改变版本，单独提交版本变更、重建并推送分支，再处理发布。设备安装时，发布归档仍须通过包名、签名和版本检查。

## 上传范围

用户明确要求上传后，GitHub 接收完整归档与外部校验文件，Gitee 接收分卷、分卷校验文件和说明。GitHub 保留各版本发布，Gitee 保留当前版本。构建操作以本地打包产物为终点。

[首次安装](first-install.md) 和 [安装更新](update.md) 使用该产物。构建与上传的具体约定见 [发布实现](../implementation/release.md) 和 [构建实现](../implementation/build.md)。
