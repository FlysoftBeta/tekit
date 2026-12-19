# 安装更新

一次更新用同一个签名 APK 替换设备上已有的安装位置。具备 Android 管理权限的 Primary 发起更新，已接入的 Daemon 根据实际安装选择路径。更新完成以 Managed Profile 中读到的构建版本为准。

```mermaid
flowchart LR
  pick["维护页选择归档或首个分卷"] --> check["校验包名、签名和版本"]
  check --> daemon["Daemon 检查现有安装位置"]
  daemon -->|"已安装 Companion"| main["更新 Main User 的 Companion"]
  daemon -->|"尚未安装 Companion"| managed["更新 Managed Profile 的 Primary"]
  main --> managed
  managed --> restart["从 Managed Profile 的已安装 APK 重启 Daemon"]
  managed --> settle["Primary 根据实际版本结算更新记录"]
```

> 构想 → Intent 用户选择一个更新包，产品更新已有安装，并以设备实际版本判断完成。

## 更新现有安装

Primary 读取发布归档里的更新 APK，分卷归档按需读取后续分卷。Primary 和 Daemon 都核验包名、签名与版本。候选版本须至少等于各现有安装中的最高版本。持久驻留的应用进程需要先重启设备，再使用安装更新。

Main User 已安装 Companion 时，Daemon 更新其目录记录和软件包，再以主侧实际安装的 APK 更新 Primary。只有 Primary 已安装时，Daemon 用请求提供的 APK 直接更新 Primary。两条路径都在确认 Managed Profile 中的目标构建后，从该位置安排 Daemon 直接替换。

更新以安装事实为准，保留 Primary 的 Companion 设置意图。Android 托管注册负责资料所有者身份，更新沿用已注册的安装目标。缺少 Companion 时，通过 [Companion 设置](companion.md) 建立主侧安装。

## 部分成功与结算

主侧软件包安装失败时，Daemon 在原 Companion 会话可用的条件下恢复目录记录。如果主侧安装已经成功，后续操作失败时保留该版本，下一次合规更新可使两侧收敛。Daemon 的替换失败时，现有进程继续服务。

Primary 保存进行中的更新记录。请求结果不确定时等待版本读回，等待到期后若再发现已安装的目标构建，记录可以结算为完成。这样应用进程被替换时丢失应答也能根据设备状态判断结果。

更新包见 [发布](release.md)，更新约定见 [安装实现](../implementation/installation.md)，直接替换与自动恢复的关系见 [Activation](activation.md)。
