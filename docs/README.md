# tekit 文档

先查[术语表](glossary.md)，再按问题选择入口。界面中的域内是 Primary 所在的 Managed Profile，域外是 Main User。域内包操作和两侧 VPN 的本地策略与运行可独立于 Daemon，域外包操作和 OEM 目录通过 Daemon 执行。前提和在线依赖见[是否依赖 Daemon](architecture/README.md#daemon-dependencies)。

## 四层各回答什么

| 层次 | 要回答的问题 | 入口 |
| --- | --- | --- |
| Primitive | 平台允许哪个身份做什么？输入、响应和 OEM 限制是什么？ | [平台接口与配套资产](primitives/README.md) |
| Idea | 用户要达到什么效果？哪些能力需要组合起来？ | 下表的构想列 |
| Architecture | 谁拥有状态？连接断开时哪些功能受影响？ | [角色、依赖与生命周期](architecture/README.md) |
| Implementation | 入口在哪里？参数、错误和升级条件是什么？ | [按实现边界查找](implementation/README.md) |

## 按业务查阅

| 问题 | 构想 | 实现 | 相关 Primitive |
| --- | --- | --- | --- |
| Android 如何托管注册，首次安装如何校验目标资料？ | [首次安装](idea/first-install.md) · [资料归属](idea/profile.md) | [设备端部署](implementation/bootstrap-helper.md) | [用户与系统接口](primitives/07-hidden-api.md) |
| Primary 和 Companion 分别提供什么？ | [Companion 配置](idea/companion.md) | [App 入口](implementation/app.md) · [UX](implementation/ui.md) | [设备设置](primitives/05-state.md) |
| 自动激活如何读取设置？ | [激活](idea/activation.md) | [状态](implementation/state.md) · [进程连接](implementation/bridge.md) | [Binder](primitives/10-bridge.md) |
| How does Primary connect Companion for status sharing and VPN forwarding? | [Companion connection](idea/companion.md#connect-companion) | [Network UI](implementation/ui.md#network-ui) · [Cross-profile handoff](implementation/bridge.md#cross-profile-handoff) | [Cross-profile Intent and URI read grants](primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |
| Companion 如何查看 Primary 保存的自动激活和 VPN 开关偏好？ | [查看域内保存的偏好](idea/companion.md#查看域内保存的偏好) | [状态共享界面](implementation/ui.md#profile-status-sharing-ui) · [跨资料查询](implementation/bridge.md#profile-status-sharing) | [跨资料 Intent 与 URI 读授权](primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |
| 域内与域外如何分别安装、卸载和核对状态？ | [应用管理](idea/mdm.md) | [安装](implementation/installation.md) · [目录](implementation/mdm.md) | [安装接口](primitives/03-install.md) · [数据提供方](primitives/01-provider.md) |
| 两个用户如何共用一个 VPN 核心？ | [VPN](idea/vpn.md) | [VPN 运行时](implementation/vpn-runtime.md) · [Rewriter](implementation/rewriter-runtime.md) | [响应资产](primitives/08-rules.md) · [传输](primitives/11-rewriter.md) |
| 更新如何影响运行中的进程？ | [更新](idea/update.md) | [安装与更新](implementation/installation.md) · [通信协议](implementation/protocol.md) | [服务连接](primitives/10-bridge.md) |
| 移除操作会影响哪些数据？ | [移除](idea/removal.md) | [删除范围与结果](implementation/removal.md) | [用户接口](primitives/07-hidden-api.md) |
| 怎样生成交付包？ | [发布](idea/release.md) | [构建](implementation/build.md) · [打包与上传](implementation/release.md) | — |

Host 端安装器和 Rewriter 的配置随交付包提供，见 [boot 使用说明](../boot/README.md)。
