import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

// The fork this source tree is copied from. The version is what the library reports as its own.
val okhttpVersion = okhttpLibs.versions.okhttp.get()

val idnaGeneratorClasspath = configurations.create("idnaGenerator")

dependencies {
    idnaGeneratorClasspath(project(":okhttp-idna-mapping-table"))
}

val generateIdnaMappingTable = tasks.register<JavaExec>("generateIdnaMappingTable") {
    val outputDirectory = layout.buildDirectory.dir("generated/okhttp/idnaMappingTable")
    outputs.dir(outputDirectory)
    classpath = idnaGeneratorClasspath
    mainClass.set("okhttp3.internal.idn.GenerateIdnaMappingTableCode")
    args(outputDirectory.get().asFile.absolutePath)
    doFirst {
        outputDirectory.get().asFile.mkdirs()
    }
}

val generateVersionSource = tasks.register<Copy>("generateVersionSource") {
    from("src/commonJvmAndroid/kotlinTemplates")
    into(layout.buildDirectory.dir("generated/okhttp/version"))
    expand("projectVersion" to okhttpVersion)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("okhttp3.internal.OkHttpInternalApi")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

kotlin {
    jvm()

    android {
        namespace = "okhttp.okhttp3"
        compileSdk {
            version = release(37)
        }
        minSdk = 28
        androidResources {
            enable = true
        }
        optimization {
            consumerKeepRules.publish = true
            consumerKeepRules.files.add(file("okhttp3.pro"))
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                api(okhttpLibs.okio)
                compileOnly(okhttpLibs.animal.sniffer.annotations)
            }
        }

        // OkHttp 5 shares one source set between the JVM and Android targets.
        val commonJvmAndroid =
            create("commonJvmAndroid") {
                dependsOn(commonMain.get())
                kotlin.srcDir(generateVersionSource.map { it.outputs })
                kotlin.srcDir(generateIdnaMappingTable.map { it.outputs })
            }

        jvmMain {
            dependsOn(commonJvmAndroid)
            dependencies {
                compileOnly(okhttpLibs.conscrypt.openjdk)
                compileOnly(okhttpLibs.openjsse)
                compileOnly(okhttpLibs.bouncycastle.bcprov)
                compileOnly(okhttpLibs.bouncycastle.bctls)
            }
        }

        androidMain {
            dependsOn(commonJvmAndroid)
            dependencies {
                compileOnly(okhttpLibs.conscrypt.openjdk)
                compileOnly(okhttpLibs.bouncycastle.bcprov)
                compileOnly(okhttpLibs.bouncycastle.bctls)
                implementation(okhttpLibs.androidx.annotation)
                implementation(okhttpLibs.androidx.startup)
            }
        }

        jvmTest {
            dependencies {
                implementation(libs.junit)
                implementation("com.squareup.okhttp3:mockwebserver3:${okhttpLibs.versions.okhttp.get()}") {
                    // The test must use this project's OkHttp, not the published artifact.
                    exclude(group = "com.squareup.okhttp3", module = "okhttp")
                }
            }
        }
    }
}
