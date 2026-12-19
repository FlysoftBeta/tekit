# Managed Profile

Managed Profile 为 Primary 和产品记录提供独立的 Android 用户空间。设备管理员通过 Android 托管注册创建资料并登记 tekit 为 Profile Owner。Bootstrap 接续部署，Daemon 服务通过校验的资料，用户从维护页发起资料删除。

```mermaid
flowchart LR
  provision["Android 建立工作资料并注册 tekit Profile Owner"] --> bootstrap["Bootstrap 校验资料、所有者与就绪状态"]
  bootstrap --> marked["已就绪、标记匹配的 Managed Profile"]
  marked --> primary["Primary 和产品记录"]
  marked --> daemon["Daemon 校验后服务该资料"]
  primary --> delete["用户确认删除 Managed Profile"]
  delete --> absent["确认该资料消失"]
  absent --> exit["清理标记与 Activation 镜像，退出 Daemon"]
```

> 构想 → Intent 让同一个 Managed Profile 承载 Primary，从正式注册到用户明确删除都能确认服务对象。

## 资料的生命周期

Android 建立工作资料并完成管理员注册，Bootstrap 校验 Main User 下唯一的、已就绪的 Managed Profile。只有 tekit 的指定管理员已注册为该资料的 Profile Owner 并激活时，才写入或复用产品标记并继续安装。资料缺失、标记冲突或管理员身份不符时，由获授权的管理员核对并通过 Android 部署流程处理。

Daemon 验证目标属于 Main User 下的 Managed Profile。系统资料与标记描述目标，Primary 的产品记录保存于该资料。进入 Primary 的操作页面还需要 Android 持续确认当前管理权限。校验失败时显示只读状态页和重装指引。Main User 是 Daemon 执行主侧操作的固定范围。安装更新处理已有的安装位置。

删除资料成功后，Primary 和产品记录随资料一起删除。Daemon 清理与该目标匹配的标记和 Activation 镜像，再退出。若要在维护页执行两项移除操作，先移除主侧 Companion，再删除 Managed Profile。删除资料后，Main User 可通过系统设置卸载 Companion。

首次建置见 [首次安装](first-install.md)，删除与主侧移除见 [移除](removal.md)，相应边界见 [架构](../architecture/README.md)。
