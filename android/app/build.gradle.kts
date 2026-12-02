import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val keystorePropertiesFile = rootProject.file("../develop/release/keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

// OEM MDM SDK credentials are build inputs: they live in develop/release (never committed) and are
// injected into BuildConfig.
val mdmSdkPropertiesFile = rootProject.file("../develop/release/mdm-sdk.properties")
val mdmSdkProperties = Properties().apply {
    if (mdmSdkPropertiesFile.isFile) {
        mdmSdkPropertiesFile.inputStream().use { load(it) }
    }
}
val mdmSdkAppId = mdmSdkProperties.getProperty("appId", "")
val mdmSdkAppSecret = mdmSdkProperties.getProperty("appSecret", "")
val mdmSdkGroupId = mdmSdkProperties.getProperty("groupId", "")

android {
    namespace = "app.tekit"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "app.tekit"
        minSdk = 28
        targetSdk = 37
        versionCode = 41
        versionName = "0.21.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "MDM_SDK_APP_ID", "\"$mdmSdkAppId\"")
        buildConfigField("String", "MDM_SDK_APP_SECRET", "\"$mdmSdkAppSecret\"")
        buildConfigField("String", "MDM_SDK_GROUP_ID", "\"$mdmSdkGroupId\"")
    }
    sourceSets["main"].assets.srcDir(rootProject.file("../mock"))
    // aapt drops directories starting with an underscore by default; metacubexd ships _nuxt.
    androidResources.ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
    buildFeatures {
        compose = true
        buildConfig = true
    }
    signingConfigs {
        if (keystorePropertiesFile.isFile) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            ndk {
                abiFilters += "x86_64"
            }
        }
        // Daemon entry points are only named in app_process command lines, which R8 cannot see.
        release {
            isMinifyEnabled = false
            ndk {
                abiFilters += "arm64-v8a"
            }
            if (keystorePropertiesFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    packaging {
        // GeckoView's libxul is large enough that storing every native library uncompressed
        // makes the update package impractical to download.
        jniLibs.useLegacyPackaging = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(project(":activation"))
    implementation(project(":bridge"))
    implementation(project(":protocol"))
    implementation(project(":vpn"))
    implementation(project(":mihomo"))
    runtimeOnly(project(":daemon"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.tooling.preview)
    debugImplementation(libs.compose.tooling)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.core)
    implementation(libs.material.color.utilities)
    implementation(libs.coroutines.android)
    implementation(project(":okhttp"))
    // GeckoView is shipped per ABI: the debug APK runs on the x86_64 emulator, the release APK
    // on the arm64-v8a device (the update package only carries arm64-v8a tekrootd).
    val geckoviewVersion = libs.versions.geckoview.get()
    debugImplementation("org.mozilla.geckoview:geckoview-x86_64:$geckoviewVersion")
    releaseImplementation("org.mozilla.geckoview:geckoview-arm64-v8a:$geckoviewVersion")
    // Self update: the App unpacks tekit-update.tar.zst before streaming it to teksystemd.
    // The @aar variant carries the Android ABI libzstd-jni.so files; the plain jar only carries
    // JVM natives that AGP strips out of the APK.
    implementation("com.github.luben:zstd-jni:1.5.7-6@aar")
    implementation("org.apache.commons:commons-compress:1.27.1")
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
    testImplementation(libs.junit)
}
