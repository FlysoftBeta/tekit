# OEM 应用目录

OEM 目录为系统应用商店提供数据。Primary 确定管理范围并让用户审阅目录变更，Daemon 按 OEM 目录的实际内容计算和应用变更。软件包是否安装由系统安装状态确认，目录是否登记由 OEM 目录确认。

```mermaid
flowchart LR
  oem["读取 OEM 应用清单"] --> plan["Daemon 比对清单、保留项与目录"]
  plan --> review["Primary 展示候选变更，用户选择"]
  review --> apply["Daemon 重新计算并应用选中项"]
  apply --> catalogue["OEM 目录"]
  catalogue --> store["系统应用商店"]
  catalogue --> matching["匹配的软件包及版本记录"]
  matching --> install["Daemon 安装至 Main User"]
  install --> readback["读取实际安装版本"]
```

> 构想 → Intent：让用户可以审阅 OEM 目录变更，并分别确认目录登记与 Main User 安装的结果。

## 应用清单与安装

Primary 按设备型号和登录授权读取 OEM 清单，并提交标准化条目及保留集合。保留集合包括托管应用、MDM 范围和未结算安装认领。Daemon 基于实时目录计算候选新增、更新和删除，应用时重新计算再提交所选变更。取得清单失败时目录保持原样。批量写入可以部分成功，成功项保留，下一次可对剩余差异重新审阅。

托管应用是 Primary 选中的 Main User 应用，系统应用商店展示管理范围外的目录记录。`mdm.install` 安装到 Main User，要求目录已登记匹配的软件包及版本，并以系统安装结果为准。安装与目录写入各自执行。卸载系统应用保留其目录项。卸载托管应用还会清理该目录项和产品管理状态。

## tekit 自身的目录记录

Daemon 根据设备共享的安装构建维护 tekit 的 Main User 目录记录。在 Companion 已安装或正在设置时写入，目的是让记录与主侧安装匹配。应用清单同步排除 tekit 自身记录。设置、更新和主侧移除各自负责该记录的生命周期。

安装白名单随安装和卸载操作管理。目录刷新是独立的 MDM 服务操作，由影响目录或其安装可见性的业务流程发起，并通过下一次目录读取观察结果。

安装与目录交互见 [MDM 实现](../implementation/mdm.md) 和 [安装实现](../implementation/installation.md)。tekit 自身的生命周期见 [Companion 设置](companion.md)、[安装更新](update.md) 与 [移除](removal.md)。
