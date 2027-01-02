plugins {
    id("com.android.library") version "9.5.3"
    id("com.android.application") version "9.5.3" apply false
}

android {
    namespace = "io.tekit.face"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 28
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
}
