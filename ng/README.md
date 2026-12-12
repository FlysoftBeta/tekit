# tekit ng

新一代实现。`ng/` 不复制旧 `android/` 的代码；这里只放按 investigation 的 primitive 重写的最小完整链路：

```text
adb install + 无障碍设置
  → App 的 AccessibilityService 驱动工程模式
  → Adb shell 里以 CLASSPATH=<已安装 APK> 启动 uid 1000 daemon
  → daemon 反向 attach App 的导出 provider
  → App 把 PackageManager / PackageInstaller binder 交给 daemon
  → daemon 写 self APP_INFO、维护 install_whitelist、提供 status/install RPC
```

没有 `rootd`、`cmd_skt`、`/data/local/tmp` 部署目录、`teksystemd` 脚本。

## 构建

```bash
cd ng
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew :app:assembleDebug
```

Windows PowerShell 用 `.\gradlew.bat :app:assembleDebug`。

## Bootstrap

```bash
ng/bootstrap/install.sh ng/app/build/outputs/apk/debug/app-debug.apk
```

脚本只做 shell 域一次性的 `adb install`、打开无障碍、启动 App。之后的激活、安装、更新都由 App 与 uid 1000 daemon 完成。

## 已实现

- `app`：最小控制台、AccessibilityService、工程模式脚本、遮罩、BridgeProvider、更新 APK 选择与 fd 上传。
- `daemon`：`DaemonMain`、system Context、外部 provider、Settings、mdmservice `APP_INFO` self 行、
  `install_whitelist`、PackageInstaller session（路径或 fd）安装/卸载、反向 bridge。
- `EnsureEngine`：无障碍、VPN app op、always-on VPN/lockdown、VPN 图标、assistant、USB/ADB、
  蓝牙 helper policy、DocumentsUI、常驻应用，每 10 秒幂等补齐。
- `MDM`：helper policy、应用目录查询/单行写入/批量应用列表 apply、self 行、安装白名单。
- `DisplayDensity`：基线、10 秒试用与确认/回滚。
- `IflyLogin`：现场读取 OEM 登录 provider。
- `Teardown`：撤销 tekit 写入的设置、白名单、helper policy、app op 和 self 目录行。
- 自更新：App 选择 APK，按 fd 安装，写目标 self 行后从新 APK 重启 daemon；无回滚。
- `LogCollector`：返回 logcat/dmesg 按需快照，不落盘。
- `hidden-api` / `bridge`：最小桩与 `IDaemonService`、`IDaemonCallback` AIDL。
- `bootstrap`：adb 安装与无障碍设置。

## 明确未实现

按 intent 列表，以下仍是后续工作：

- VPN 引擎、MITM/rewriter、桌面隐藏、云端策略 mock；
- assistant dock 与完整控制台 UI；
- 云端应用列表请求的鉴权与网络传输（当前只接收并 apply 已归一化的列表）；
- 持续日志采集、显示密度/登录/应用列表的完整 UI；
- 真机上的工程模式、MDM provider、安装白名单与静默安装验证。

这些能力应继续按 `investigation-restored/primitives/` 的接口补齐，而不是把旧 `android/` 的代码搬进来。
