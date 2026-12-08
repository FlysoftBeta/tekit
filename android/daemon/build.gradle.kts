plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

val defaultMitmPem = rootProject.file("../develop/release/cert/iflytek.pem")
    .takeIf { it.isFile }
    ?.readText()
    ?.replace("\\", "\\\\")
    ?.replace("\"", "\\\"")
    ?.replace("\r", "")
    ?.replace("\n", "\\n")
    ?: ""

android {
    namespace = "app.tekit.daemon"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 28
        buildConfigField("String", "DEFAULT_MITM_PEM", "\"$defaultMitmPem\"")
        externalNativeBuild {
            cmake {
                targets += "tekrootd"
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
    }
    buildFeatures {
        buildConfig = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    testOptions {
        // android.util.Log in the code under test answers nothing instead of throwing.
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(project(":bridge"))
    implementation(project(":activation"))
    implementation(project(":mitm"))
    compileOnly(project(":hidden-api"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
