# 首次安装

首次安装通过主机发起 Bootstrap，为未配置的设备建立可运行的 Managed Profile、Primary 和 Daemon。

```mermaid
flowchart LR
  host["主机提供签名 APK 与可选配置"] --> profile["准备 Managed Profile"]
  profile --> primary["安装并启动 Primary"]
  primary --> daemon["直接启动 Daemon"]
  daemon --> proof["主机检查资料、标记、安装与进程"]
  primary -.-> setup["Daemon 接入后由 Primary 发起 Companion 设置"]
```

> 构想 → Intent：一次 Bootstrap 建立可运行的 Managed Profile，Main User 中的 Companion 由独立的设置流程装配。

## 配置链

1. 主机提交已签名的 APK 和可选安装配置。设备侧准备安装条件，再由 APK 内的资料辅助程序根据应用随包携带的策略创建或接管 Managed Profile。
2. 设备侧在就绪的 Managed Profile 中安装并启动 Primary。安装配置由 Primary 校验，只有新建的产品记录接收该配置。无效配置会被记录并忽略。
3. Bootstrap 针对已确认的 Managed Profile 直接启动 Daemon。主机确认资料及标记一致、Primary 已安装、对应的 Daemon 进程存在。Primary 与 Daemon 的实际连接是后续产品流程的前提。

Bootstrap 的验证范围止于 Managed Profile。Profile Owner 不参与该流程，也没有启动网络检查。Main User 中的 Companion 和主侧策略由 [Companion 设置](companion.md) 处理。

## 中途失败

资料冲突保留现场，供操作者核对系统资料与标记。安装或启动中途失败时，已经建立的资料、标记和安装仍可供重跑复用。Bootstrap 通过重跑恢复，资料与安装不会自动回退。

资料生命周期见 [Managed Profile](profile.md)。主机所用产物见 [发布](release.md)，设备端约定见 [Bootstrap 实现](../implementation/bootstrap-helper.md)。
