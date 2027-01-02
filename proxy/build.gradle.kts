import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.inject.Inject
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "app.tekit.mihomo"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 28
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
}

abstract class PrepareMihomoForks @Inject constructor(
    private val execOperations: ExecOperations,
    private val fileSystemOperations: FileSystemOperations,
) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val moduleFiles: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val patchDirectory: DirectoryProperty

    @get:Input
    abstract val goExecutable: Property<String>

    @get:Input
    @get:Optional
    abstract val goModuleCache: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val work = outputDirectory.get().asFile
        val patches = patchDirectory.get().asFile
        val replacements = mutableListOf<String>()
        for (name in listOf("mihomo", "tailscale")) {
            val path = "github.com/metacubex/$name"
            val info = ByteArrayOutputStream()
            execOperations.exec {
                workingDir(patches.parentFile)
                commandLine(goExecutable.get(), "mod", "download", "-json", path)
                standardOutput = info
            }
            val module = JsonSlurper().parseText(info.toString(Charsets.UTF_8)) as Map<*, *>
            val upstream = File(module["Dir"] as String)
            val patch = patches.resolve("$name-${module["Version"]}.patch")
            check(patch.isFile) { "No ${patch.name} for the pinned Go dependency" }
            val destination = work.resolve(name)
            fileSystemOperations.sync {
                from(upstream)
                into(destination)
            }
            execOperations.exec {
                workingDir(destination)
                environment("GIT_CEILING_DIRECTORIES", work.absolutePath)
                commandLine("git", "apply", "--no-index", patch.absolutePath)
            }
            replacements.add("-replace=$path=${destination.invariantSeparatorsPath}")
        }
        val modFile = work.resolve("go.mod")
        for (file in moduleFiles.files) {
            file.copyTo(work.resolve(file.name), overwrite = true)
        }
        execOperations.exec {
            workingDir(patches.parentFile)
            commandLine(goExecutable.get(), "mod", "edit", "-modfile=${modFile.absolutePath}", *replacements.toTypedArray())
        }
    }
}

abstract class BuildMihomo @Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:Input
    abstract val goExecutable: Property<String>

    @get:Input
    abstract val goArch: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val compiler: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val forks: DirectoryProperty

    @get:OutputFile
    abstract val library: RegularFileProperty

    @TaskAction
    fun build() {
        val source = sourceDirectory.get().asFile
        val output = library.get().asFile
        val mihomoVersion = Regex("""(?m)^\s*(?:require +)?github\.com/metacubex/mihomo\s+(\S+)""")
            .find(source.resolve("go.mod").readText())?.groupValues?.get(1)
            ?: error("go.mod must declare a mihomo version")

        execOperations.exec {
            workingDir(source)
            environment("GOOS", "android")
            environment("GOARCH", goArch.get())
            environment("CGO_ENABLED", "1")
            environment("CC", "\"${compiler.get().asFile.absolutePath}\"")
            commandLine(
                goExecutable.get(),
                "build",
                "-mod=readonly",
                "-modfile=${forks.get().file("go.mod").asFile.absolutePath}",
                "-buildmode=c-shared",
                "-tags=with_gvisor,cmfa",
                "-trimpath",
                "-ldflags=-s -w -X github.com/metacubex/mihomo/constant.Version=$mihomoVersion",
                "-o", output.absolutePath,
                ".",
            )
        }
        Files.delete(output.resolveSibling("libmihomo.h").toPath())
    }
}

abstract class GenerateMihomoJniLibs @Inject constructor(
    private val fileSystemOperations: FileSystemOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val libraries: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        fileSystemOperations.sync {
            from(libraries)
            include("*/libmihomo.so")
            into(outputDirectory)
        }
    }
}

val go = providers.environmentVariable("GO").let {
    if (System.getProperty("os.name").startsWith("Windows")) it.orElse("C:/Program Files/Go/bin/go.exe") else it
}
val ndkVersion = android.ndkVersion
val ndkBin = androidComponents.sdkComponents.sdkDirectory.map {
    it.dir("ndk/$ndkVersion/toolchains/llvm/prebuilt/windows-x86_64/bin")
}
val nativeOutputs = layout.buildDirectory.dir("intermediates/mihomo/jniLibs")
val prepareMihomoForks = tasks.register<PrepareMihomoForks>("prepareMihomoForks") {
    moduleFiles.from("src/main/go/go.mod", "src/main/go/go.sum")
    patchDirectory.set(layout.projectDirectory.dir("src/main/go/forks"))
    goExecutable.set(go)
    goModuleCache.set(providers.environmentVariable("GOMODCACHE"))
    outputDirectory.set(layout.buildDirectory.dir("intermediates/mihomo/forks"))
}
val arm64 = tasks.register<BuildMihomo>("buildMihomoArm64") {
    sourceDirectory.set(layout.projectDirectory.dir("src/main/go"))
    goExecutable.set(go)
    goArch.set("arm64")
    compiler.set(ndkBin.map { it.file("aarch64-linux-android31-clang.cmd") })
    forks.set(prepareMihomoForks.flatMap { it.outputDirectory })
    library.set(nativeOutputs.map { it.file("arm64-v8a/libmihomo.so") })
}
val x86_64 = tasks.register<BuildMihomo>("buildMihomoX86_64") {
    sourceDirectory.set(layout.projectDirectory.dir("src/main/go"))
    goExecutable.set(go)
    goArch.set("amd64")
    compiler.set(ndkBin.map { it.file("x86_64-linux-android31-clang.cmd") })
    forks.set(prepareMihomoForks.flatMap { it.outputDirectory })
    library.set(nativeOutputs.map { it.file("x86_64/libmihomo.so") })
}
val mihomoJniLibs = tasks.register<GenerateMihomoJniLibs>("generateMihomoJniLibs") {
    dependsOn(arm64, x86_64)
    libraries.set(nativeOutputs)
    outputDirectory.set(layout.buildDirectory.dir("generated/mihomo/jniLibs"))
}
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(mihomoJniLibs, GenerateMihomoJniLibs::outputDirectory)
}
