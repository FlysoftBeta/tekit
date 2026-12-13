# bootstrap

Host script and shell-side helper that install the APK for the first time over one adb session.
The helper runs as uid 2000; it never holds system permission and never writes the OEM provider
itself. The self `APP_INFO` row is written by the engineering-mode `Adb shell`, which executes
`content` as uid 1000.

## Prerequisites

- One device visible to `adb devices`, USB debugging allowed, device unlocked.
- The vendor packages this targets are present: `com.sprd.engineermode` and
  `com.iflytek.mdmservice`.
- A built APK. The pushed file is the App APK itself; it contains the `adb` module's classes, so
  the helper and the App come from the same artifact. Default:
  `ng/app/build/outputs/apk/debug/app-debug.apk`.
- `adb` in `PATH`.

## Run

```bash
ng/bootstrap/install.sh [path/to/app-debug.apk]
```

The path is resolved from the working directory when given; the default is resolved from this
directory (`../app/build/outputs/apk/debug/app-debug.apk`). From `ng/`:

```bash
./bootstrap/install.sh
```

The script runs:

```bash
adb push "$APK" /data/local/tmp/tekit-bootstrap.apk
adb shell CLASSPATH=/data/local/tmp/tekit-bootstrap.apk app_process /system/bin \
    --nice-name=tekit-adb app.tekit.adb.BootstrapMain /data/local/tmp/tekit-bootstrap.apk
```

The exit status is the helper's: `0` means the row, the install and the settings are in
place; `1` means a required step failed. An `EXIT` trap removes
`/data/local/tmp/tekit-bootstrap.apk` on both paths.

## What the helper does

1. Reads the APK metadata with the shell `PackageManager`: package name, `versionCode`,
   `versionName` (falling back to `versionCode`), signer DER MD5, APK file MD5 and byte size.
   The APK must be `app.tekit`; anything else aborts before the row is written.
2. Starts `com.sprd.engineermode/.EngineerModeActivity` with `am start -W` (10 s timeout).
3. Connects `UiAutomation`, drives `DEBUG&LOG` → `Adb shell`, and runs one command as uid 1000:

   ```text
   if /system/bin/content query --uri content://com.iflytek.mdmservice.provider.AppInfoProvider/policy --projection PACKAGE_NAME --where "PACKAGE_NAME='app.tekit'" | grep -q app.tekit; then /system/bin/content update --uri content://com.iflytek.mdmservice.provider.AppInfoProvider/policy --bind appId:l:1922656 --bind name:s:tekit --bind packageName:s:app.tekit --bind downloadUrl:s:https://api.changyan.com/tekit/apk/<md5>.apk --bind type:i:0 --bind size:l:<size> --bind versionCode:i:<versionCode> --bind versionName:s:<versionName> --bind appSignature:s:<signature> --bind md5:s:<md5> --bind rating:f:5.0 --where "PACKAGE_NAME='app.tekit'"; else /system/bin/content insert --uri content://com.iflytek.mdmservice.provider.AppInfoProvider/policy --bind appId:l:1922656 --bind name:s:tekit --bind packageName:s:app.tekit --bind downloadUrl:s:https://api.changyan.com/tekit/apk/<md5>.apk --bind type:i:0 --bind size:l:<size> --bind versionCode:i:<versionCode> --bind versionName:s:<versionName> --bind appSignature:s:<signature> --bind md5:s:<md5> --bind rating:f:5.0; fi
   ```

   A `versionName` containing spaces is passed as one quoted `--bind` argument. Home is pressed
   and `UiAutomation` is disconnected on every path. `Error`, `Exception`, `SecurityException` or
   `Permission Denial` in the page output aborts the run before anything is installed.

   This `content` command is the permitted CLI exception: only the engineering-mode `Adb shell`
   runs it, and it must run as uid 1000 there.
4. Only after the row command succeeds:
   - merges `app.tekit` into `Settings.Global.install_whitelist` (`;a;b;` form, existing entries
     preserved) through the settings provider;
   - installs the pushed APK with the Android `PackageInstaller` API: the session is created,
     written (`openWrite("base.apk")` + `fsync`) and committed by the shell uid, and a local
     `IIntentSender` receives the result (`STATUS_SUCCESS`, `STATUS_PENDING_USER_ACTION` or a
     failure message). No `pm install`;
   - sets `android:activate_vpn` to `MODE_ALLOWED` with the hidden `AppOpsManager.setMode`
     reflection API, using the shell Context; a refusal is reported and never retried through the
     `appops` CLI;
   - merges `app.tekit/app.tekit.EngineerModeActivationService` into
     `Settings.Secure.enabled_accessibility_services` and sets `accessibility_enabled=1` through
     the settings provider;
   - `am start -W -n app.tekit/.MainActivity`; a failure is reported and does not undo the
     install or the row;
   - verifies the package with `PackageManager.getPackageInfo` and the returned
     `applicationInfo`, then deletes the pushed APK and exits 0.

## Remaining CLI calls

| Step | Why it is not an Android API call |
| --- | --- |
| engineering-mode `content` row | Must run as uid 1000 on the vendor `Adb shell`; the provider needs that identity. |
| `am start -W` | A shell `app_process` has no ActivityManager ProcessRecord, so `Context.startActivity` and `IActivityManager.startActivity` are unusable; waiting for the launch (`-W`) also gives a usable result. |

Settings (`install_whitelist`, accessibility), AppOps and package installation all use their
system services; the helper has no `settings`, `appops` or `pm` child processes.

## What it does not do

- It does not start `tekit-daemon` and never runs the engineering-mode command that launches the
  daemon. The App activates the daemon after it starts.
- It does not open the OEM provider, use `ContentResolver`, or run `content` through
  `ProcessBuilder`: that would be uid 2000 and signature-permission-denied. Only the
  engineering-mode session executes the row command, as uid 1000.
- It does not use `su` or root, does not create `/data/local/tmp/tekit`, and keeps no state.
- It does not grant runtime permissions and does not change MDM policy beyond the self row, the
  install whitelist and the accessibility settings.
- It does not uninstall or roll back. Re-running is idempotent: the query finds the row, the
  command updates it, and the install session replaces the installed App.

## Failure states

- Row step fails: nothing is installed. The device stays as it was; fix the engineering-mode UI or
  permissions and rerun.
- Row succeeds, install session fails or reports `STATUS_PENDING_USER_ACTION`: "row present,
  package missing" is the safe intermediate state. Check the install whitelist and the session
  owner, then rerun the script; the next run updates the row.
- The OEM still removes the App: check that the row's `versionCode`/`appSignature`/`md5` match the
  pushed APK and whether `mdmstore` picked the row up. This is the known release blocker; do not
  hide it with retries.
- `MainActivity` is absent (App phase not implemented yet): the script still reports success and
  leaves the App installed.
