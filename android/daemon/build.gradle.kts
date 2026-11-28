plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.tekit.daemon"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 28
        externalNativeBuild {
            cmake {
                targets += "tekrootd"
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets["debug"].assets.srcDir(layout.buildDirectory.dir("native-assets/debug").get().asFile)
    sourceSets["release"].assets.srcDir(layout.buildDirectory.dir("native-assets/release").get().asFile)
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

val prepareDebugNative = tasks.register<Copy>("prepareDebugNative") {
    dependsOn("externalNativeBuildDebug")
    from(layout.buildDirectory.dir("native")) {
        include("*/tekrootd")
    }
    into(layout.buildDirectory.dir("native-assets/debug/tekrootd"))
}

val prepareReleaseNative = tasks.register<Copy>("prepareReleaseNative") {
    dependsOn("externalNativeBuildRelease")
    from(layout.buildDirectory.dir("native")) {
        include("*/tekrootd")
    }
    into(layout.buildDirectory.dir("native-assets/release/tekrootd"))
}

tasks.configureEach {
    when {
        name.lowercase().contains("lint") && name.contains("Release") -> dependsOn(prepareReleaseNative)
        name.lowercase().contains("lint") -> dependsOn(prepareDebugNative)
        name == "mergeDebugAssets" -> dependsOn(prepareDebugNative)
        name == "mergeReleaseAssets" -> dependsOn(prepareReleaseNative)
    }
}

dependencies {
    implementation(project(":bridge"))
    implementation(project(":activation"))
    implementation(project(":mitm"))
    compileOnly(project(":hidden-api"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
