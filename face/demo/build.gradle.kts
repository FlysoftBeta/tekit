plugins {
    id("com.android.application")
}

android {
    namespace = "io.tekit.face.demo"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "io.tekit.face.demo"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets.named("main") {
        assets.directories.add(rootProject.layout.projectDirectory.dir("models").asFile.absolutePath)
    }
}

dependencies {
    implementation(project(":"))
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
}
