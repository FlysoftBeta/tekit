package app.tekit.install

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.DisplayMetrics
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** A package file that cannot be installed; the message is shown to the user as it is. */
class InstallPackageException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * One package ready to install: the base APK, all splits of the bundle and the OBB files. Which
 * splits are installed is a set of their names; [plan] holds the choices and the default.
 *
 * The APKs are private copies, so what was inspected is what gets installed. The owner calls
 * [delete] once the install ended or was declined.
 */
internal class PreparedInstall(
    val base: LocalApk,
    val plan: SplitPlan,
    private val splitFiles: Map<String, File>,
    private val expansions: Expansions?,
    private val directory: File,
) {
    /** The size of each split by name. */
    val splitSizes: Map<String, Long> = splitFiles.mapValues { it.value.length() }

    /** The APKs of an install with the [selected] splits in session order, base first. */
    fun apks(selected: Set<String>): List<File> = listOf(base.file) + splitsOf(selected)

    private fun splitsOf(selected: Set<String>): List<File> =
        plan.splits.filter { it.name in selected }.map { splitFiles.getValue(it.name) }

    val expansionSize: Long get() = expansions?.size ?: 0L

    /**
     * The launcher icon, or the system's default one. The default splits take part because a
     * density split can hold the bitmaps.
     */
    fun loadIcon(packageManager: PackageManager): Drawable {
        val info = packageManager.getPackageArchiveInfo(base.file.path, 0)?.applicationInfo
            ?: return packageManager.defaultActivityIcon
        info.sourceDir = base.file.path
        info.publicSourceDir = base.file.path
        val splits = splitsOf(plan.defaults)
        if (splits.isNotEmpty()) {
            val paths = splits.map { it.path }.toTypedArray()
            info.splitSourceDirs = paths
            info.splitPublicSourceDirs = paths
        }
        // PackageManager caches icons by package name, so loadIcon could return the installed one.
        return try {
            packageManager.getResourcesForApplication(info).getDrawable(info.icon, null)
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        } catch (failure: Resources.NotFoundException) {
            null
        } ?: packageManager.defaultActivityIcon
    }

    /** Writes the OBB files to `Android/obb/<package>`; a package without any does nothing. */
    fun writeExpansions() {
        expansions?.write(
            File(Environment.getExternalStorageDirectory(), "Android/obb/${base.packageName}"),
        )
    }

    fun delete() {
        directory.deleteRecursively()
    }
}

/** The OBB [entries] of [archive], which stay there until the package is installed. */
internal class Expansions(
    private val archive: File,
    private val entries: List<String>,
    val size: Long,
) {
    fun write(target: File) {
        if (!target.isDirectory && !target.mkdirs()) throw IOException("无法创建目录 $target")
        ZipFile(archive).use { zip ->
            entries.forEach { name ->
                val entry = zip.getEntry(name) ?: throw IOException("$name 已不在安装包中")
                // Only the last path segment is used, so an entry cannot name another directory.
                val file = File(target, name.substringAfterLast('/'))
                val partial = File(target, "${file.name}.tmp")
                try {
                    zip.extract(entry, partial)
                    if (!partial.renameTo(file)) throw IOException("无法写入 $file")
                } finally {
                    partial.delete()
                }
            }
        }
    }
}

/**
 * Reads the package formats the managed installer accepts: a plain APK, and the zip bundles APKS
 * (SAI and bundletool), APKM and XAPK.
 *
 * The format is recognised from the content, because a `content:` URI may have no file name. An APK
 * has its own manifest at the zip root; a bundle has APK entries.
 */
internal object InstallPackages {
    private val EXTENSIONS = listOf(".apk", ".apks", ".apkm", ".xapk")
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
    private const val STALE_MS = 24 * 60 * 60 * 1000L

    class BundleEntries(val apks: List<String>, val expansions: List<String>, val expansionSize: Long)

    fun isPackageFile(name: String): Boolean = EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

    /** Copies and unpacks [uri] into the install cache. Blocking I/O: call it off the main thread. */
    fun prepare(context: Context, uri: Uri): PreparedInstall {
        val root = File(context.cacheDir, "install")
        purge(root)
        val directory = File(root, UUID.randomUUID().toString())
        if (!directory.mkdirs()) throw IOException("无法创建安装缓存 $directory")
        try {
            return prepare(context, uri, directory)
        } catch (failure: Throwable) {
            directory.deleteRecursively()
            throw failure
        }
    }

    private fun prepare(context: Context, uri: Uri, directory: File): PreparedInstall {
        // A bundle on shared storage is read in place: its APKs are copied out before they are
        // inspected, so a second full copy would only cost space.
        val shared = uri.path?.takeIf { uri.scheme == ContentResolver.SCHEME_FILE }?.let(::File)
        if (shared != null && !(shared.isFile && shared.canRead())) {
            throw InstallPackageException("无法读取 ${shared.path}，请检查文件和存储权限")
        }
        val archive = shared ?: File(directory, "package").also { copy(context, uri, it) }
        val entries = bundleEntries(archive)
        if (entries == null) {
            val apk = File(directory, "base.apk")
            if (shared != null) {
                archive.copyTo(apk)
            } else if (!archive.renameTo(apk)) {
                throw IOException("无法写入 $apk")
            }
            val base = ManagedApps.inspectForInstall(context, apk)
            return PreparedInstall(base, SplitPlan.NONE, emptyMap(), null, directory)
        }
        val apks = extractApks(archive, entries.apks, directory)
        val base = SplitSelection.base(apks.keys.toList())
        val splits = (apks - base).entries.associate { (apk, file) -> apk.manifest.split!! to file }
        val plan = SplitSelection.plan(
            names = splits.keys.toList(),
            device = deviceTraits(context),
            installed = installedSplits(context, base.manifest.packageName),
        )
        val expansions = if (entries.expansions.isEmpty()) {
            if (shared == null) archive.delete()
            null
        } else {
            Expansions(archive, entries.expansions, entries.expansionSize)
        }
        return PreparedInstall(
            base = ManagedApps.inspectForInstall(context, apks.getValue(base)),
            plan = plan,
            splitFiles = splits,
            expansions = expansions,
            directory = directory,
        )
    }

    /** The bundle's contents, or null when [archive] is to be read as one APK. */
    internal fun bundleEntries(archive: File): BundleEntries? {
        val zip = try {
            ZipFile(archive)
        } catch (failure: ZipException) {
            // PackageManager accepts some APKs that ZipFile refuses, so it gets to decide on those.
            if (isZip(archive)) return null
            throw InstallPackageException(
                "不是 APK、APKS、APKM 或 XAPK 文件（加密的旧版 APKM 无法安装）",
                failure,
            )
        }
        return zip.use {
            if (it.getEntry(ApkManifest.ENTRY) != null) return null
            val files = it.entries().asSequence().filterNot(ZipEntry::isDirectory).toList()
            val apks = installableApks(files.map(ZipEntry::getName))
            if (apks.isEmpty()) throw InstallPackageException("文件中没有可安装的 APK")
            val expansions = files.filter { entry -> entry.name.endsWith(".obb", ignoreCase = true) }
            BundleEntries(apks, expansions.map(ZipEntry::getName), expansions.sumOf(ZipEntry::getSize))
        }
    }

    /**
     * The APK entries worth inspecting. A bundletool archive keeps its splits in two directories and
     * also holds standalone and instant APKs, which are alternatives to the splits.
     */
    internal fun installableApks(names: List<String>): List<String> {
        val apks = names.filter { it.endsWith(".apk", ignoreCase = true) }
        return if (apks.any(::isBundletoolSplit)) apks.filter(::isBundletoolSplit) else apks
    }

    /**
     * One APK per split of a bundletool archive, which repeats a split once per SDK variant as
     * `<name>_2.apk`, `<name>_3.apk`. The unnumbered name belongs to the variant with the lowest SDK,
     * which every later version can run, and taking it for all splits keeps them consistent. Other
     * archives are returned unchanged.
     */
    internal fun firstVariants(apks: List<BundleApk>): List<BundleApk> =
        if (apks.none { isBundletoolSplit(it.entry) }) {
            apks
        } else {
            apks.groupBy { it.manifest }.map { (_, same) -> same.minBy { it.entry.length } }
        }

    private fun isBundletoolSplit(name: String): Boolean =
        name.startsWith("splits/") || name.startsWith("asset-slices/")

    private fun extractApks(
        archive: File,
        names: List<String>,
        directory: File,
    ): Map<BundleApk, File> {
        val files = LinkedHashMap<BundleApk, File>()
        ZipFile(archive).use { zip ->
            names.forEachIndexed { index, name ->
                val file = File(directory, "$index.apk")
                zip.extract(zip.getEntry(name) ?: throw IOException("$name 已不在安装包中"), file)
                val manifest = try {
                    ApkManifest.read(file)
                } catch (failure: IOException) {
                    throw InstallPackageException("无法解析 $name：${failure.describe()}", failure)
                }
                files[BundleApk(name, manifest)] = file
            }
        }
        val kept = firstVariants(files.keys.toList()).toSet()
        (files.keys - kept).forEach { files.remove(it)?.delete() }
        return files
    }

    private fun installedSplits(context: Context, packageName: String): Set<String> =
        try {
            context.packageManager.getPackageInfo(packageName, 0).splitNames.orEmpty().toSet()
        } catch (failure: PackageManager.NameNotFoundException) {
            emptySet()
        }

    private fun deviceTraits(context: Context): DeviceTraits {
        val locales = context.resources.configuration.locales
        return DeviceTraits(
            abis = Build.SUPPORTED_ABIS.toList(),
            // The panel's own density: tekit can override the current one.
            densityDpi = DisplayMetrics.DENSITY_DEVICE_STABLE,
            languages = (0 until locales.size()).map { locales[it].language },
        )
    }

    private fun copy(context: Context, uri: Uri, target: File) {
        val input = try {
            context.contentResolver.openInputStream(uri)
        } catch (failure: SecurityException) {
            throw InstallPackageException("没有读取该文件的权限", failure)
        } ?: throw InstallPackageException("无法打开 $uri")
        input.use { source -> target.outputStream().use { source.copyTo(it) } }
    }

    private fun isZip(file: File): Boolean =
        file.inputStream().use { input ->
            val magic = ByteArray(ZIP_MAGIC.size)
            input.read(magic) == magic.size && magic.contentEquals(ZIP_MAGIC)
        }

    /** Removes what a killed process left behind; a package waiting for its user is younger. */
    private fun purge(root: File) {
        val oldest = System.currentTimeMillis() - STALE_MS
        root.listFiles()?.filter { it.lastModified() < oldest }?.forEach { it.deleteRecursively() }
    }
}

private fun ZipFile.extract(entry: ZipEntry, target: File) {
    getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
}
