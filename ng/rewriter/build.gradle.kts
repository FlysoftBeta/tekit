import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    // OkHttp types are part of the server's public surface (the injected upstream client).
    api(project(":okhttp"))
    implementation(project(":protocol"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:${okhttpLibs.versions.okhttp.get()}") {
        // The test must exercise this project's OkHttp, not the published artifact.
        exclude(group = "com.squareup.okhttp3", module = "okhttp")
    }
}
