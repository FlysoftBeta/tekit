import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "app.tekit"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.tekit"
        minSdk = 28
        targetSdk = 37
        versionCode = 55
        versionName = "2.0.0-ng"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    implementation(project(":protocol"))
    implementation(project(":bridge"))
    implementation(project(":daemon"))
    implementation(project(":activation"))
    implementation(project(":adb"))
    testImplementation("junit:junit:4.13.2")
}
