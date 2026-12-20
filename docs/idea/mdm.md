# OEM 应用目录

OEM 目录为系统应用列表和域外安装提供软件包记录。Primary 跟踪用户发起的域外目录操作和安装，让用户分别查看目录登记和系统安装结果，并审阅同步带来的目录变更。

```mermaid
flowchart LR
  oem["读取 OEM 应用清单"] --> plan["Daemon 比对清单、保留项与目录"]
  plan --> review["Primary 展示候选变更，用户选择"]
  review --> apply["Daemon 重新计算并应用选中项"]
  apply --> catalogue["OEM 目录"]
  catalogue --> store["系统应用"]
  file["用户选择域外安装包"] --> register["登记 MDM 目录"]
  register --> catalogue
  file --> install["安装到域外"]
  catalogue --> install
  install --> readback["读取域外安装版本"]
```

> 构想 → Intent：让用户可以审阅 OEM 目录变更，并分别确认目录登记与 Main User 安装的结果。

## 应用清单与安装

Primary 按设备型号和登录授权读取 OEM 清单，并提交标准化条目及保留集合。保留集合覆盖用户的域外登记、安装和待确认记录。Daemon 基于实时目录计算候选新增、更新和删除，应用时重新计算再提交所选变更。取得清单失败时目录保持原样。批量写入可以部分成功，成功项保留，下一次可对剩余差异重新审阅。

「我的应用」展示 Managed Profile 内的应用。安装或卸载完成后，Primary 查询当前资料里的实际安装状态。「域外应用」把用户跟踪的 Main User 软件包与目录对应起来，同时展示各自的状态。用户可单独登记目录、安装软件包、删除目录或卸载软件包。域外安装要求目录已有匹配的包名与版本，删除目录可能触发 OEM 管理服务清理软件包。「系统应用」展示域外应用范围之外的目录条目，卸载后保留目录项供后续安装。

## tekit 自身的目录记录

Daemon 根据设备共享的安装构建维护 tekit 的 Main User 目录记录。在 Companion 已安装或正在设置时写入，目的是让记录与主侧安装匹配。应用清单同步排除 tekit 自身记录。设置、更新和主侧移除各自负责该记录的生命周期。

安装白名单随安装和卸载操作管理。目录刷新是独立的 MDM 服务操作，由影响目录或其安装可见性的业务流程发起，并通过下一次目录读取观察结果。

安装与目录交互见 [MDM 实现](../implementation/mdm.md) 和 [安装实现](../implementation/installation.md)。tekit 自身的生命周期见 [Companion 设置](companion.md)、[安装更新](update.md) 与 [移除](removal.md)。
