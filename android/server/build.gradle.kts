import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

application {
    mainClass.set("app.tekit.server.MainKt")
}

dependencies {
    implementation(project(":protocol"))
    testImplementation(libs.junit)
}
