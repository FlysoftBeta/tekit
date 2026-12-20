# Managed Profile

Managed Profile 为 Primary 和产品记录提供独立的 Android 用户空间。Bootstrap 建置工作资料，`Settings.Global.tekit_managed_profile_user` 指向该资料。用户从维护页发起资料删除。

```mermaid
flowchart LR
  fresh["Android 创建工作资料"] --> marked["Bootstrap 保存新资料指针"]
  marked --> primary["Primary 和产品记录"]
  marked --> daemon["Daemon 校验后服务该资料"]
  primary --> delete["用户确认删除 Managed Profile"]
  delete --> absent["确认该资料消失"]
  absent --> exit["清理标记与 Activation 镜像，退出 Daemon"]
```

> 构想 → Intent 让同一个 Managed Profile 承载 Primary，从正式注册到用户明确删除都能确认服务对象。

## 资料的生命周期

Bootstrap 复用指针指定的用户。没有指针时，Android 按系统策略创建工作资料，Bootstrap 立即保存用户 ID，再安装 Primary 并登记 Profile Owner。

Daemon 验证目标属于 Main User 下的 Managed Profile。Primary 的产品记录保存于该资料。设置、安装和 Dock 入口要求当前用户与资料指针一致，并具有本侧 Android 管理权限。校验失败时显示只读状态页和重装指引。Main User 是 Daemon 执行主侧操作的固定范围。安装更新处理已有的安装位置。

Deleting the work profile removes Primary and its product record. After confirming deletion, Daemon clears the matching profile pointer and activation mirror and exits. To perform both actions from Maintenance, remove Companion first. After profile deletion, Companion can be uninstalled from Android settings in Main User.

首次建置见 [首次安装](first-install.md)，删除与主侧移除见 [移除](removal.md)，相应边界见 [架构](../architecture/README.md)。
