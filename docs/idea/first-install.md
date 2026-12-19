# 首次安装

首次安装由设备管理员完成 Android 工作资料注册，再由主机通过 Bootstrap 部署 Primary 和 Daemon。

```mermaid
flowchart LR
  admin["设备管理员在 Android 中确认注册"] --> profile["Android 建立工作资料并授予 tekit Profile Owner"]
  host["主机提供签名 APK 与可选配置"] --> verify["校验资料、管理身份与就绪状态"]
  profile --> verify
  verify --> primary["安装并启动 Primary"]
  primary --> daemon["直接启动 Daemon"]
  daemon --> proof["主机检查资料、标记、安装与进程"]
  primary -.-> setup["Daemon 接入后由 Primary 发起 Companion 设置"]
```

> 构想 → Intent 由 Android 确认工作资料的管理员身份，Bootstrap 在已获授权的资料内完成产品部署。

## 配置链

1. 获授权的管理员通过组织批准的方式在 Main User 中安装签名 APK，打开「tekit 管理员部署」。设备支持工作资料、当前未发现其他资料且系统策略允许时，入口交给 Android 展示并确认注册流程。出现移除现有工作资料的提示时应取消部署。资料初始系统应用由 Android 部署流程决定。
2. 管理员完成系统配置，确认工作资料已启用并解锁后，主机用同一签名 APK 和可选配置运行 Bootstrap。Bootstrap 验证 Main User 下唯一的 Managed Profile 及其 tekit Profile Owner 和就绪状态，再安装并启动 Primary。安装配置由 Primary 校验，只有新建的产品记录接收有效配置。
3. Bootstrap 针对已确认的 Managed Profile 直接启动 Daemon。主机确认资料及标记一致、Primary 已安装、对应的 Daemon 进程存在。Primary 与 Daemon 的实际连接是后续产品流程的前提。

Bootstrap 验证 Managed Profile 的注册与进程，Primary 和 Daemon 的会话负责后续产品流程。Main User 中的 Companion 和主侧策略由 [Companion 设置](companion.md) 处理。工作资料的 Profile Owner 权限属于该资料，Main User 的 Assistant 跳转和 VPN 转发需要主用户自己的管理授权。主侧权限校验失败时，对应入口显示只读权限状态。

## 中途失败

遇到已有资料、第三方所有者、标记冲突或系统策略阻止注册时，由获授权的设备管理员核对设备状态。资料停用、暂停或锁定时，按 Android 的系统流程完成配置、启用和解锁。安装或启动中途失败时，Bootstrap 保留资料、标记和安装状态供重跑复用，每次重跑重新验证资料与所有者。

资料生命周期见 [Managed Profile](profile.md)。主机所用产物见 [发布](release.md)，设备端约定见 [Bootstrap 实现](../implementation/bootstrap-helper.md)。
