plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.tekit.daemon"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    defaultConfig {
        minSdk = 31
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(project(":bridge"))
    implementation(project(":mitm"))
    compileOnly(project(":hidden-api"))
    testImplementation(libs.junit)
}
