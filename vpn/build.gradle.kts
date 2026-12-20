import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
}

// The certificate contains a private key and is a private build input, like the keystore. The path
// resolves from the project root.
val defaultRewriterPem = rootProject.file("develop/release/cert/iflytek.pem")
    .takeIf { it.isFile }
    ?.readText()
    .orEmpty()

fun buildConfigString(value: String): String =
    "\"" + value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\r", "")
        .replace("\n", "\\n") + "\""

android {
    namespace = "app.tekit.vpn"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 28
        buildConfigField("String", "DEFAULT_REWRITER_PEM", buildConfigString(defaultRewriterPem))
    }

    // The local-policy routes answer with the project's mock bodies.
    sourceSets["main"].assets.srcDir("../mock")

    // aapt drops directories starting with an underscore by default; metacubexd ships _nuxt.
    androidResources.ignoreAssetsPattern =
        "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    // VpnConfig exposes LocalPolicy, so the App needs the rewriter types on its classpath.
    api(project(":rewriter"))
    implementation(project(":mihomo"))
    implementation(project(":protocol"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
