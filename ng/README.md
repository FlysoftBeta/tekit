# tekit ng

Phase 0 Gradle skeleton of the rewritten tekit. The obsolete ng prototype was discarded and none of
its code is reused; every module is empty on purpose.

Architecture and phase plan: [develop/tmp/ng/architecture-plan.md](../develop/tmp/ng/architecture-plan.md).

## Build

`JAVA_HOME` must point at the Android Studio JDK. Gradle discovers the Android SDK through the
gitignored `ng/local.properties` (`sdk.dir=%LOCALAPPDATA%/Android/Sdk`). From `ng/`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :protocol:test :app:assembleDebug
```

## Versions

- AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3.
- `compileSdk = 37`, `compileSdkMinor = 2`, build-tools 37.0.0, `minSdk = 28`, Java 17.
- App `versionCode = 55` and `versionName = "2.0.0-ng"` are provisional until the first ng release.
