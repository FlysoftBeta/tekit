plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    alias(libs.plugins.android.kotlin.multiplatform.library) apply false
    id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
}
