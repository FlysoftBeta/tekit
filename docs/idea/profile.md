# Managed Profile

Managed Profile 为 Primary 和产品记录提供独立的 Android 用户空间。Bootstrap 建立这个空间，Daemon 服务经验证的资料，用户用维护页上的独立操作删除资料。

```mermaid
flowchart LR
  bootstrap["Bootstrap"] --> marked["已就绪、标记匹配的 Managed Profile"]
  marked --> primary["Primary 和产品记录"]
  marked --> daemon["Daemon 校验后服务该资料"]
  primary --> delete["用户确认删除 Managed Profile"]
  delete --> absent["确认该资料消失"]
  absent --> exit["清理标记与 Activation 镜像，退出 Daemon"]
```

> 构想 → Intent：让同一个 Managed Profile 承载 Primary，从首次安装到用户明确删除都能确认服务对象。

## 资料的生命周期

首次安装用应用随包携带的资料策略创建 Managed Profile，写入产品标记，等资料可用后才安装 Primary。复跑可接管标记匹配的资料。未标记的资料或标记冲突需要操作者处理，运行中的产品不自动接管或修复资料。Profile Owner 不参与创建、验证或删除。

Daemon 验证目标属于 Main User 下的 Managed Profile。系统资料与标记描述目标，Primary 的产品记录保存于该资料。Main User 是 Daemon 执行主侧操作的固定范围。安装更新只替换已有的安装位置。

删除资料成功后，Primary 和产品记录随资料一起删除。Daemon 清理与该目标匹配的标记和 Activation 镜像，再退出。若要在维护页执行两项移除操作，先移除主侧 Companion，再删除 Managed Profile。删除资料后，Main User 可通过系统设置卸载 Companion。

首次建置见 [首次安装](first-install.md)，删除与主侧移除见 [移除](removal.md)，相应边界见 [架构](../architecture/README.md)。
