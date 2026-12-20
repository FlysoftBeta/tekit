plugins {
    id("com.android.application")
}

android {
    namespace = "app.tekit.fixture"
    compileSdk = 37
    compileSdkMinor = 2
    defaultConfig {
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
}
