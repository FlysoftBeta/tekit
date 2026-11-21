# boot

Boot 侧三个独立的 Node.js 项目，pnpm workspace 管理。只有 Android 侧使用 Kotlin。

```
boot/
  pnpm-workspace.yaml
  server/      设备注册、DeviceConfig、应用目录、APK 分发
  network/     外部 boot network：MDM mock/reject 与 APK 分发
  installer/   adb 首次安装：推送 APK/配置/启动脚本，启动 eng
  certs/       本地证书（gitignore）
  apps/        本地 APK（gitignore）
```

## 启动

```bash
cd boot
pnpm install

pnpm server
pnpm network
pnpm installer
```

三个项目都只读取自己目录下的 `config.json`，不接受命令行参数。首次使用：

```bash
cp server/config.example.json server/config.json
cp network/config.example.json network/config.json
cp installer/config.example.json installer/config.json
```

- `server` 与 `network` 是两套进程、两套配置，互不启动；`server` 不包含 boot network。
- `installer` 只连 server，通过 adb 完成首次安装；不安装 APK，不启动 boot network。
- `config.json`、`certs/`、`apps/`、`data/` 都在 `boot/.gitignore` 里，不提交。

## 边界

- server 负责设备与应用数据；APK 下载地址由 `server` 的 `download` 配置拼出，实际内容由外部 boot network 提供。
- network 负责 MDM 域名的 mock/reject 与 APK 文件；`api.changyan.com` 的 APK 路径由 `network` 的 `apk` 配置决定。
- installer 只做 adb 推送和工程模式启动；APK 的 MDM 商店安装仍由用户手动完成。
