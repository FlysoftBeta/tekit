# 首次安装

首次安装由设备管理员完成 Android 工作资料注册，再由主机通过 Bootstrap 部署 Primary。Bootstrap 在确认 Primary 就绪后尝试辅助启动 Daemon。

```mermaid
flowchart LR
  admin["设备管理员在 Android 中确认注册"] --> profile["Android 建立工作资料并授予 tekit Profile Owner"]
  owner["使用者解锁两个用户并授权 ADB"] --> verify["校验主用户和工作资料"]
  host["主机提供签名 APK 与可选配置"] --> verify
  profile --> verify
  verify --> primary["安装并启动 Primary"]
  primary --> ready["Primary 页面返回就绪回执"]
  ready --> proof["主机核对回执、资料标记与安装"]
  ready --> daemon["辅助启动 Daemon 并报告进程观察"]
  daemon -.-> setup["Daemon 接入后由 Primary 发起 Companion 设置"]
```

> 构想 → Intent 由 Android 确认工作资料的管理员身份，Bootstrap 在已获授权的资料内完成产品部署。

## 配置链

1. 获授权的管理员通过组织批准的方式在 Main User 中安装签名 APK，解锁 Main User 并关闭锁屏界面后打开「tekit 管理员部署」。设备支持工作资料、当前未发现其他资料且系统策略允许时，Android 展示注册流程并由管理员确认。出现移除现有工作资料的提示时应取消部署。资料初始系统应用由 Android 部署流程决定。
2. 管理员完成注册并启用工作资料。使用者解锁 Main User 和工作资料，将 Main User 保持在前台，并在设备上授权 ADB 连接。主机用同一签名 APK 和可选配置运行 Bootstrap。Bootstrap 验证 Main User 下唯一的 Managed Profile 及其 tekit Profile Owner 和就绪状态，再安装并启动 Primary。
3. Primary 的设置页恢复到前台、获得焦点并加载产品记录后，复核资料解锁和管理权限，并为本次启动提供回执。安装配置由 Primary 校验，只有新建的产品记录接收有效配置。主机核对回执中的资料和版本、资料标记及安装结果。
4. Bootstrap 在 Primary 就绪后尝试辅助启动 Daemon，主机单独报告按进程名观察的结果。Primary 与 Daemon 的实际连接是后续产品流程的前提。

Main User 中的 Companion 和主侧策略由 [Companion 设置](companion.md) 处理。工作资料的 Profile Owner 权限属于该资料，Main User 的 Assistant 跳转和 VPN 转发需要主用户自己的管理授权。主侧权限校验失败时，对应入口显示只读权限状态。

## 中途失败

遇到已有资料、第三方所有者、标记冲突或系统策略阻止注册时，由获授权的设备管理员核对设备状态。资料停用、暂停或锁定时，按 Android 的系统流程完成配置、启用和解锁。安装或 Primary 启动中途失败时，Bootstrap 保留资料、标记和安装状态供重跑复用，每次重跑重新验证资料与所有者。Primary 部署已核对且 Daemon 辅助启动未获观测时，安装器报告部署成功和辅助启动警告。

资料生命周期见 [Managed Profile](profile.md)。主机所用产物见 [发布](release.md)，设备端约定见 [Bootstrap 实现](../implementation/bootstrap-helper.md)。
