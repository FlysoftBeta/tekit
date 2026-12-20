# Daemon Activation

Activation 启动服务指定 Managed Profile 的 Daemon。设备重启或 Daemon 缺席时可由 Companion 自动发起，具备当前 Android 管理权限的 Primary 可从状态页手动发起。主动停止会抑制本次开机内的自动启动。

```mermaid
flowchart LR
  primary["Primary's saved automatic Activation preference"] --> policy["Daemon receives device policy"]
  policy --> mirror["Main User mirror for installed Companion"]
  primary -->|"Fresh authorized read through status sharing"| auto["Companion requires both values on"]
  mirror --> auto
  marker["Selected Managed Profile"] --> auto
  auto --> daemon["Daemon for the selected Managed Profile"]
  manual["Manual Activation in Primary"] --> daemon
  first["Bootstrap"] --> daemon
  update["Update"] --> daemon
  daemon --> attached["Daemon connects to Primary"]
```

> **Intent** Let Primary's saved preference control automatic Activation even when Daemon is unavailable. Daemon connects back to confirm readiness for the selected Managed Profile.

## 自动与手动入口

Primary's status page shows the saved automatic Activation preference. Users can turn it off while Daemon is unavailable. Turning it on requires Daemon to be ready. Daemon updates the Main User mirror separately.

Companion requires the Main User mirror to be on and uses [status sharing](companion.md#查看域内保存的偏好) to confirm that Primary's saved preference is on before each automatic attempt. If either value is off, either read is unavailable or the sharing grant is absent or revoked, Companion skips the attempt. A saved off value blocks the next check even while the mirror remains on.

Companion 在屏幕解锁、Android 已连接无障碍服务且目标标记可用时检查 Daemon。当前目标已有 Daemon、当前开机与软件包周期已尝试或本次开机已受主动停止抑制时，自动路径结束检查。无障碍服务接入、解锁、Daemon 断开和点击 Companion 入口可以触发检查。自动路径只面向标记所指的 Managed Profile。每个开机与软件包周期最多发起一次自动尝试，软件包替换开启新周期。

通过 Android 管理权限检查的 Primary 状态页提供手动入口，目标是 Primary 所在的 Managed Profile。手动入口独立于自动标记和自动触发条件，接入结果由 Daemon 确认。失去管理权限时打开的是只读重装指引页。Primary 开机路径协调本资料的 VPN，自动 Activation 由 Companion 负责。

## 启动和停止的边界

Bootstrap 收到 Primary 就绪回执后尝试启动 Daemon，安装更新安排同一目标的 Daemon 替换。主动停止由 Daemon 尝试写入当前开机的抑制值，即使写入失败也会继续停止。域内包操作和两侧 VPN 可独立运行，在线依赖见[架构](../architecture/README.md#daemon-dependencies)。

Main User 尚未安装 Companion 时，可以从 [首次安装](first-install.md) 恢复 Bootstrap，也可在 Daemon 接入后通过 [Companion 设置](companion.md) 安装它。直接替换见 [安装更新](update.md)，删除范围见 [移除](removal.md)。
