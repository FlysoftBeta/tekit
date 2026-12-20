# Daemon Activation

Activation 启动服务指定 Managed Profile 的 Daemon。设备重启或 Daemon 缺席时可由 Companion 自动发起，具备当前 Android 管理权限的 Primary 可从状态页手动发起。主动停止会抑制本次开机内的自动启动。

```mermaid
flowchart LR
  primary["Primary 的自动 Activation 意图"] --> policy["Daemon 接收设备策略"]
  policy --> mirror["已安装 Companion 时写入 Main User 镜像"]
  mirror --> auto["Companion 检查目标与启动条件"]
  marker["Managed Profile 标记"] --> auto
  auto --> daemon["为 Managed Profile 启动 Daemon"]
  manual["Primary 状态页手动 Activation"] --> daemon
  first["Bootstrap 直接启动"] --> daemon
  update["安装更新直接替换"] --> daemon
  daemon --> attached["Daemon 接入 Primary"]
```

> 构想 → Intent 让自动和手动 Activation 服务同一个 Managed Profile，以 Daemon 接入确认设备管理恢复。

## 自动与手动入口

Primary 的状态页显示产品记录中的保存值。Daemon 就绪后才允许修改开关。Companion 使用 Main User 上一次成功同步的值，缺失或无法识别时按关闭处理。若保存后连接中断，或域外写入失败，两侧的值可能不同。状态页上的开关不能用来确认域外已生效。

[状态共享](companion.md#查看域内保存的偏好)让用户在 Companion 查看 Primary 保存的自动激活偏好。自动启动判断使用 Main User 镜像和本次尝试的条件，实际激活结果以 Daemon 回连为准。

Companion 在屏幕解锁、Android 已连接无障碍服务且目标标记可用时检查 Daemon。当前目标已有 Daemon、当前开机与软件包周期已尝试或本次开机已受主动停止抑制时，自动路径结束检查。无障碍服务接入、解锁、Daemon 断开和点击 Companion 入口可以触发检查。自动路径只面向标记所指的 Managed Profile。每个开机与软件包周期最多发起一次自动尝试，软件包替换开启新周期。

通过 Android 管理权限检查的 Primary 状态页提供手动入口，目标是 Primary 所在的 Managed Profile。手动入口独立于自动标记和自动触发条件，接入结果由 Daemon 确认。失去管理权限时打开的是只读重装指引页。Primary 开机路径协调本资料的 VPN，自动 Activation 由 Companion 负责。

## 启动和停止的边界

Bootstrap 校验已由 Android 托管注册的资料后启动 Daemon，安装更新安排同一目标的 Daemon 替换。主动停止由 Daemon 尝试写入当前开机的抑制值，即使写入失败也会继续停止。域内包操作和两侧 VPN 可独立运行，在线依赖见[架构](../architecture/README.md#daemon-dependencies)。

Main User 尚未安装 Companion 时，可以从 [首次安装](first-install.md) 恢复 Bootstrap，也可在 Daemon 接入后通过 [Companion 设置](companion.md) 安装它。直接替换见 [安装更新](update.md)，删除范围见 [移除](removal.md)。
