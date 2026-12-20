import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// The OEM credentials are private build inputs. The path resolves from the project root; a missing
// file leaves every field empty.
val mdmSdkProperties = Properties().apply {
    val file = rootProject.file("develop/release/mdm-sdk.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

// Release signing credentials are private build inputs. The property's relative storeFile resolves
// against the project root.
val keystorePropertiesFile = rootProject.file("develop/release/keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val tekitProductVersion = libs.versions.tekitProductVersion.get()

abstract class GenerateTekitVersionAsset : DefaultTask() {
    @get:Input
    abstract val productVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val version = productVersion.get()
        require(version.matches(Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"""))) {
            "Invalid tekit product version: $version"
        }
        val output = outputDirectory.file("tekit-version.properties").get().asFile
        output.parentFile.mkdirs()
        output.writeText("productVersion=$version\n")
    }
}

android {
    namespace = "app.tekit"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.tekit"
        minSdk = 28
        targetSdk = 37
        versionCode = libs.versions.tekitAndroidCode.get().toInt()
        versionName = libs.versions.tekitAndroidName.get()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "PRODUCT_VERSION", buildConfigString(tekitProductVersion))
        buildConfigField(
            "String",
            "MDM_SDK_APP_ID",
            buildConfigString(mdmSdkProperties.getProperty("appId").orEmpty()),
        )
        buildConfigField(
            "String",
            "MDM_SDK_APP_SECRET",
            buildConfigString(mdmSdkProperties.getProperty("appSecret").orEmpty()),
        )
        buildConfigField(
            "String",
            "MDM_SDK_GROUP_ID",
            buildConfigString(mdmSdkProperties.getProperty("groupId").orEmpty()),
        )
    }

    // aapt drops directories starting with an underscore by default; the metacubexd assets merged
    // from :vpn ship `_nuxt`.
    androidResources.ignoreAssetsPattern =
        "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"

    buildFeatures {
        aidl = true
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
        release {
            // R8 shrinks and optimizes the release; proguard-rules.pro keeps the tekit names and
            // the entrypoints that are resolved by name.
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            ndk {
                abiFilters += "arm64-v8a"
            }
            if (keystorePropertiesFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val generateVersionAsset =
            tasks.register<GenerateTekitVersionAsset>("generate${variantName}TekitVersionAsset") {
                productVersion.set(tekitProductVersion)
                outputDirectory.set(layout.buildDirectory.dir("generated/assets/tekitVersion/${variant.name}"))
            }
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateVersionAsset,
            GenerateTekitVersionAsset::outputDirectory,
        )
    }
}

// An unsigned release is not a valid artifact. Any release task fails before it runs when the
// private keystore properties are absent; debug builds are unaffected.
gradle.taskGraph.whenReady {
    if (keystorePropertiesFile.isFile) {
        return@whenReady
    }
    val releaseRequested = allTasks.any { task ->
        task.project == project && task.name.contains("Release")
    }
    if (releaseRequested) {
        throw GradleException(
            "Release signing is not configured: ${keystorePropertiesFile.absolutePath} is " +
                "missing. Create it with storeFile, storePassword, keyAlias and keyPassword " +
                "before building a release.",
        )
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    implementation(project(":protocol"))
    implementation(project(":bridge"))
    implementation(project(":activation"))
    // app_process loads these entry points from the APK. App code uses :bridge and :protocol.
    runtimeOnly(project(":bootstrap"))
    runtimeOnly(project(":daemon"))
    // The private Debug Binder fixture calls the Daemon's generic dispatcher.
    debugImplementation(project(":daemon"))
    implementation(project(":vpn"))
    // The config editor validates profiles through MihomoCore; :vpn keeps :mihomo internal.
    implementation(project(":mihomo"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    // TekitIcons maps every icon of the App to the Material TwoTone set; the App keeps no
    // hand-drawn vectors.
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // The dock derives each task tile's colors from its icon or snapshot through Material 3's
    // color extraction; the version matches the app this was ported from.
    implementation("com.materialkolor:material-color-utilities:6.1.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Self update unpacks the composite tar.zst package inside the App process.
    implementation("com.github.luben:zstd-jni:1.6.0-1@aar")
    implementation("org.apache.commons:commons-compress:1.28.0")
    // GeckoView is shipped per ABI: the debug APK runs on the x86_64 emulator, the release APK
    // on the arm64-v8a device.
    val geckoviewVersion = "161.0.20261130185826"
    debugImplementation("org.mozilla.geckoview:geckoview-x86_64:$geckoviewVersion")
    releaseImplementation("org.mozilla.geckoview:geckoview-arm64-v8a:$geckoviewVersion")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("junit:junit:4.13.2")
    // The JVM tests build and unpack the fixture with the JAR variant; the App uses the AAR.
    testImplementation("com.github.luben:zstd-jni:1.6.0-1")
}
