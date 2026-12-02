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
    namespace = "app.tekit.vpn"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    defaultConfig {
        minSdk = 28
        buildConfigField("String", "DEFAULT_MITM_PEM", "\"$defaultMitmPem\"")
    }
    // aapt drops directories starting with an underscore by default; metacubexd ships _nuxt.
    androidResources.ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(project(":mitm"))
    implementation(project(":mihomo"))
    implementation(project(":protocol"))
    implementation(libs.serialization)
    api(libs.coroutines.core)
    implementation(libs.core)
    testImplementation(libs.junit)
}
