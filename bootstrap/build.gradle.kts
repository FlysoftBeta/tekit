import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
}

android {
    namespace = "app.tekit.adb"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 28
        buildConfigField("int", "VERSION_CODE", libs.versions.tekitAndroidCode.get())
        buildConfigField("String", "VERSION_NAME", "\"${libs.versions.tekitAndroidName.get()}\"")
        buildConfigField("String", "PRODUCT_VERSION", "\"${libs.versions.tekitProductVersion.get()}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    implementation(project(":activation"))
    implementation(project(":protocol"))
    compileOnly(project(":hidden-api"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
