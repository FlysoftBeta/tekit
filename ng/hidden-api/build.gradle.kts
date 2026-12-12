plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

val androidSdk = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: "${System.getenv("LOCALAPPDATA")}/Android/Sdk"

dependencies {
    compileOnly(files("$androidSdk/platforms/android-36/android.jar"))
}
