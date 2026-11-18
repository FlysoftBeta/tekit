plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The stubs reference public framework types (IBinder, Bundle, ...) from android.jar.
dependencies {
    compileOnly(files("${System.getenv("LOCALAPPDATA")}/Android/Sdk/platforms/android-37.0/android.jar"))
}
