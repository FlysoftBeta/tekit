import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    implementation(project(":protocol"))
    api(project(":okhttp"))
    testImplementation(libs.junit)
    testImplementation("com.squareup.okhttp3:mockwebserver3:${libs.versions.okhttp.get()}") {
        // Tests run against the vendored OkHttp from :okhttp, not the published artifact.
        exclude(group = "com.squareup.okhttp3", module = "okhttp")
    }
}
