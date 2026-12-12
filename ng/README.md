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

- `app`：最小控制台、AccessibilityService、工程模式脚本、遮罩、BridgeProvider。
- `daemon`：`DaemonMain`、system Context、外部 provider、Settings、mdmservice `APP_INFO` self 行、
  `install_whitelist`、PackageInstaller session 安装/卸载、反向 bridge、status/self.ensure/self.install RPC。
- `hidden-api`：`IActivityManager`、`IContentProvider`、`IPackageManager`、`IPackageInstaller` 等最小桩。
- `bridge`：`IDaemonService` / `IDaemonCallback` AIDL。
- `bootstrap`：adb 安装与无障碍设置。

## 明确未实现

按 intent 列表，以下仍是后续工作，不在当前 walking skeleton 里：

- VPN、MITM/rewriter、桌面隐藏、云端策略 mock；
- assistant dock、完整控制台 UI、应用列表同步；
- 显示密度、日志收集、OEM 登录态、MDM helper policy 的完整 UI；
- 无回滚自更新的 App 下载/选择与 daemon 重启闭环；
- 真机上的工程模式、MDM provider、安装白名单验证。

这些能力应继续按 `investigation-restored/primitives/` 的接口补齐，而不是把旧 `android/` 的代码搬进来。
