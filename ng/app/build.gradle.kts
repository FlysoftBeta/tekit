plugins {
    id("com.android.application")
}

android {
    namespace = "app.tekit"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tekit"
        minSdk = 28
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    lint {
        // The companion is sideloaded on an Android 9 baseline, not distributed through Play.
        disable += "ExpiredTargetSdkVersion"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(project(":daemon"))
    implementation(project(":bridge"))
}
