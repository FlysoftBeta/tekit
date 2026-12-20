# 首次安装

Bootstrap 是 tekit 工作资料的建置入口。它在适配的 Android 9 设备上创建或复用工作资料，部署 Primary。Primary 就绪后，Bootstrap 尝试辅助启动 Daemon。

```mermaid
flowchart LR
  owner["使用者解锁主用户并授权 ADB"] --> pointer{"已有资料指针？"}
  pointer -->|有| install["在指定资料部署 Primary"]
  pointer -->|无| create["Android 创建资料，Bootstrap 记录指针"]
  create --> install
  install --> ready["Primary 页面返回就绪回执"]
  ready -.-> daemon["辅助启动 Daemon 并报告进程观察"]
  daemon -.-> setup["Daemon 接入后由 Primary 发起 Companion 设置"]
```

> 构想 → Intent 由同一个工作资料指针定位首次部署和重试，以 Primary 页面就绪确认部署结果。

## 配置链

1. 获授权的设备使用者解锁 Main User、关闭锁屏界面、将 Main User 保持在前台，并在设备上授权 ADB 连接。主机使用签名部署 APK 和可选配置运行 Bootstrap。
2. 有资料指针时，Bootstrap 在该资料内继续部署。没有指针时，由 Android 按系统策略创建工作资料。创建成功后 Bootstrap 立即写入指针，再安装 Primary 并登记 tekit 为 Profile Owner。初装和重装均由 Bootstrap 配置 Primary 所需的部署授权。
3. Primary 页面就绪后返回回执，主机据此核对部署。Bootstrap 单独尝试辅助启动 Daemon，主机报告进程观察结果。后续产品流程依赖 Primary 与 Daemon 建立会话。

Main User 中的 Companion 和主侧策略由 [Companion 设置](companion.md) 处理。工作资料的 Profile Owner 权限属于该资料，Main User 的 Assistant 跳转和 VPN 转发需要主用户自己的管理授权。主侧权限校验失败时，对应入口显示只读权限状态。

## 中途失败

Android 拒绝创建或指定资料无法完成部署时，Bootstrap 报告失败。部署授权缺失且运行时无法恢复时，由管理员重新运行 Bootstrap。重跑继续使用已保存的指针。Primary 部署成功且辅助启动失败时，主机报告单独的 Daemon 警告。

资料生命周期见 [Managed Profile](profile.md)。主机所用产物见 [发布](release.md)，设备端约定见 [Bootstrap 实现](../implementation/bootstrap-helper.md)。
