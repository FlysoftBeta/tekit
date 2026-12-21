package app.tekit.primary.apps

import android.content.ContentResolver
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.DisplayMetrics
import app.tekit.protocol.describe
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import org.json.JSONException
import org.json.JSONObject

/** A package file that cannot be installed; the message is shown to the user as it is. */
class InstallPackageException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A base or split APK that Primary can reopen from the inspected source. */
internal class StreamedFile(
    val size: Long,
    val md5: String,
    private val open: () -> InputStream,
) {
    fun writeTo(sink: OutputStream) {
        open().use { input -> input.copyTo(sink, 64 * 1024) }
    }
}

/**
 * One package ready to install: the base APK, all splits of the bundle and the OBB files. Which
 * splits are installed is a set of their names; [plan] holds the choices and the default.
 *
 * The APKs stay in the opened package. Each [StreamedFile] reads its bytes again at install time and
 * carries the MD5 recorded during inspection. [ProfileInstall] checks the MD5 while writing a profile
 * install, and the daemon does the check for an outside install. The owner calls [close] once the
 * install ends or is declined.
 *
 * [installedProfileVersion] is the Managed Profile version observed during preparation for that target.
 */
internal class PreparedInstall(
    val base: LocalApk,
    val plan: SplitPlan,
    private val baseFile: StreamedFile,
    private val splitFiles: Map<String, StreamedFile>,
    private val expansions: Expansions?,
    private val icon: (PackageManager) -> Drawable,
    private val source: ParcelFileDescriptor?,
    val installedProfileVersion: PackageVersion? = null,
) {
    /** The size of each split by name. */
    val splitSizes: Map<String, Long> = splitFiles.mapValues { it.value.size }

    /** The APKs of an install with the [selected] splits in session order, base first. */
    fun files(selected: Set<String>): List<StreamedFile> =
        listOf(baseFile) + plan.splits.filter { it.name in selected }.map { splitFiles.getValue(it.name) }

    val expansionSize: Long get() = expansions?.size ?: 0L

    fun requireOutsideCompatible(): Int {
        if (expansions != null) {
            throw InstallPackageException("此安装包包含 OBB 数据包。tekit 无法写入域外的 OBB 目录，请选择不含 OBB 的安装包。")
        }
        return base.requireCatalogueVersion()
    }

    /** The launcher icon, or the system's default one. */
    fun loadIcon(packageManager: PackageManager): Drawable = icon(packageManager)

    /** Writes the OBB files to `Android/obb/<package>`; a package without any does nothing. */
    fun writeExpansions() {
        expansions?.write(
            File(Environment.getExternalStorageDirectory(), "Android/obb/${base.packageName}"),
        )
    }

    fun close() {
        try {
            source?.close()
        } catch (failure: IOException) {
            // The descriptor was only read; nothing is lost when it fails to close.
        }
    }
}

/** The OEM catalogue and Main User installation requests use positive signed 32-bit codes. */
internal fun LocalApk.requireCatalogueVersion(): Int {
    if (longVersionCode !in 1L..Int.MAX_VALUE.toLong()) {
        throw InstallPackageException("域外目录无法表示版本号 $longVersionCode。")
    }
    return longVersionCode.toInt()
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
 *
 * The package is read where it is: a `file:` URI by its path, any other URI through its descriptor
 * as `/proc/self/fd/<n>`. Nothing is copied, so the source must allow random access; a source that
 * only streams is refused.
 */
internal object InstallPackages {
    private val EXTENSIONS = listOf(".apk", ".apks", ".apkm", ".xapk")
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
    private const val ICON_ENTRY = "icon.png"
    private const val MAX_METADATA_BYTES = 1024 * 1024
    private const val MAX_ICON_BYTES = 4 * 1024 * 1024

    /** The metadata files of the bundle formats and the key of the app's name in each. */
    private val METADATA = listOf(
        "manifest.json" to "name",
        "info.json" to "app_name",
        "meta.sai_v2.json" to "label",
        "meta.sai_v1.json" to "label",
    )

    class BundleEntries(val apks: List<String>, val expansions: List<String>, val expansionSize: Long)

    fun isPackageFile(name: String): Boolean = EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

    /** Opens and inspects [uri] in place for [target]. Call it off the main thread. */
    fun prepare(context: Context, uri: Uri, target: InstallTarget = InstallTarget.MANAGED_PROFILE): PreparedInstall {
        val shared = uri.path?.takeIf { uri.scheme == ContentResolver.SCHEME_FILE }?.let(::File)
        if (shared != null) {
            if (!(shared.isFile && shared.canRead())) {
                throw InstallPackageException("无法读取 ${shared.path}，请检查文件和存储权限")
            }
            return prepare(context, shared, null, target)
        }
        val descriptor = openSeekable(context, uri)
        try {
            return prepare(context, File("/proc/self/fd/${descriptor.fd}"), descriptor, target)
        } catch (failure: Throwable) {
            try {
                descriptor.close()
            } catch (closeFailure: IOException) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private fun prepare(
        context: Context,
        archive: File,
        source: ParcelFileDescriptor?,
        target: InstallTarget,
    ): PreparedInstall {
        val entries = bundleEntries(archive)
        val prepared = if (entries == null) {
            val base = inspectForInstall(context, archive)
            val file = StreamedFile(base.size, base.md5) { FileInputStream(archive) }
            PreparedInstall(
                base = base,
                plan = SplitPlan.NONE,
                baseFile = file,
                splitFiles = emptyMap(),
                expansions = null,
                icon = { packageManager -> archiveIcon(packageManager, archive) },
                source = source,
                installedProfileVersion = installedProfilePackage(context, base.packageName, target)?.toVersion(),
            )
        } else ZipFile(archive).use { zip ->
            val apks = inspectApks(archive, zip, entries.apks)
            val base = SplitSelection.base(apks.keys.toList())
            val baseApk = apks.getValue(base)
            val packageName = base.manifest.packageName
            val installed = installedProfilePackage(context, packageName, target)
            val installedApp = installed?.applicationInfo
            val splits = (apks - base).entries.associate { (apk, read) ->
                apk.manifest.split!! to StreamedFile(read.size, read.md5, zipEntry(archive, apk.entry))
            }
            val plan = SplitSelection.plan(
                names = splits.keys.toList(),
                device = deviceTraits(context),
                installed = installed?.splitNames.orEmpty().toSet(),
            )
            val label = bundleLabel(zip)
                ?: installedApp?.let { context.packageManager.getApplicationLabel(it).toString() }
                ?: packageName
            val local = validateForInstall(baseApk.toLocalApk(label))
            val iconBytes = zip.getEntry(ICON_ENTRY)?.let { readEntry(zip, it, MAX_ICON_BYTES) }
            PreparedInstall(
                base = local,
                plan = plan,
                baseFile = StreamedFile(baseApk.size, baseApk.md5, zipEntry(archive, base.entry)),
                splitFiles = splits,
                expansions = entries.expansions.takeIf { it.isNotEmpty() }?.let {
                    Expansions(archive, it, entries.expansionSize)
                },
                icon = { packageManager -> bundleIcon(packageManager, iconBytes, installedApp) },
                source = source,
                installedProfileVersion = installed?.toVersion(),
            )
        }
        if (target == InstallTarget.MAIN_USER) prepared.requireOutsideCompatible()
        return prepared
    }

    /** Opens [uri] for reading; a descriptor without random access cannot be read in place. */
    private fun openSeekable(context: Context, uri: Uri): ParcelFileDescriptor {
        val descriptor = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (failure: SecurityException) {
            throw InstallPackageException("没有读取该文件的权限", failure)
        } catch (failure: FileNotFoundException) {
            throw InstallPackageException("无法打开 $uri", failure)
        } ?: throw InstallPackageException("无法打开 $uri")
        val seekable = descriptor.statSize >= 0 && try {
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            true
        } catch (failure: ErrnoException) {
            false
        }
        if (!seekable) {
            descriptor.close()
            throw InstallPackageException("这个来源只能顺序读取，请先把文件保存到本地存储再安装")
        }
        return descriptor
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
            apks.groupBy { it.manifest.packageName to it.manifest.split }
                .map { (_, same) -> same.minBy { it.entry.length } }
        }

    private fun isBundletoolSplit(name: String): Boolean =
        name.startsWith("splits/") || name.startsWith("asset-slices/")

    /** Reads every APK entry once, in place: its manifest, signer, MD5 and size. */
    private fun inspectApks(
        archive: File,
        zip: ZipFile,
        names: List<String>,
    ): Map<BundleApk, StreamedApk> {
        val apks = LinkedHashMap<BundleApk, StreamedApk>()
        names.forEach { name ->
            val entry = zip.getEntry(name) ?: throw IOException("$name 已不在安装包中")
            val read = try {
                zip.getInputStream(entry).use { ApkStream.read(it) }
            } catch (failure: IOException) {
                throw InstallPackageException("无法解析 $name：${failure.describe()}", failure)
            }
            apks[BundleApk(name, read.manifest)] = read
        }
        val kept = firstVariants(apks.keys.toList()).toSet()
        return apks.filterKeys { it in kept }
    }

    private fun zipEntry(archive: File, name: String): () -> InputStream = {
        val zip = ZipFile(archive)
        try {
            val entry = zip.getEntry(name) ?: throw IOException("$name 已不在安装包中")
            object : FilterInputStream(zip.getInputStream(entry)) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        zip.close()
                    }
                }
            }
        } catch (failure: Throwable) {
            zip.close()
            throw failure
        }
    }

    private fun StreamedApk.toLocalApk(label: String): LocalApk {
        val longVersionCode = manifest.versionCode
            ?: throw InstallPackageException("${manifest.packageName} 的清单没有 versionCode")
        return LocalApk(
            packageName = manifest.packageName,
            longVersionCode = longVersionCode,
            manifestVersionName = manifest.versionName,
            signature = signature
                ?: throw InstallPackageException("${manifest.packageName} 没有签名证书"),
            md5 = md5,
            size = size,
            label = label,
        )
    }

    /** The app's name from the bundle's own metadata file, when it has one. */
    private fun bundleLabel(zip: ZipFile): String? =
        METADATA.firstNotNullOfOrNull { (name, key) ->
            val entry = zip.getEntry(name) ?: return@firstNotNullOfOrNull null
            try {
                val text = String(readEntry(zip, entry, MAX_METADATA_BYTES), Charsets.UTF_8)
                JSONObject(text).optString(key).takeIf { it.isNotBlank() }
            } catch (failure: JSONException) {
                null
            } catch (failure: IOException) {
                null
            }
        }

    /**
     * The bundle's `icon.png`, then the Managed Profile installation's icon for a Managed Profile
     * install, then the system's default icon. The base APK stays inside the bundle.
     */
    private fun bundleIcon(packageManager: PackageManager, bytes: ByteArray?, installed: ApplicationInfo?): Drawable {
        val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        if (bitmap != null) return BitmapDrawable(Resources.getSystem(), bitmap)
        return installed?.let { packageManager.getApplicationIcon(it) } ?: packageManager.defaultActivityIcon
    }

    /** The launcher icon of a plain APK at [apk], or the system's default one. */
    private fun archiveIcon(packageManager: PackageManager, apk: File): Drawable {
        val info = packageManager.getPackageArchiveInfo(apk.path, 0)?.applicationInfo
            ?: return packageManager.defaultActivityIcon
        info.sourceDir = apk.path
        info.publicSourceDir = apk.path
        // PackageManager caches icons by package name, so loadIcon could return the installed one.
        return try {
            packageManager.getResourcesForApplication(info).getDrawable(info.icon, null)
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        } catch (failure: Resources.NotFoundException) {
            null
        } ?: packageManager.defaultActivityIcon
    }

    private fun readEntry(zip: ZipFile, entry: ZipEntry, limit: Int): ByteArray {
        if (entry.size > limit) throw IOException("${entry.name} is larger than $limit bytes")
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        if (bytes.size > limit) throw IOException("${entry.name} is larger than $limit bytes")
        return bytes
    }

    private fun installedProfilePackage(context: Context, packageName: String, target: InstallTarget): PackageInfo? {
        if (target != InstallTarget.MANAGED_PROFILE) return null
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun PackageInfo.toVersion(): PackageVersion =
        PackageVersion(versionName?.takeIf(String::isNotBlank) ?: longVersionCode.toString(), longVersionCode)

    private fun deviceTraits(context: Context): DeviceTraits {
        val locales = context.resources.configuration.locales
        return DeviceTraits(
            abis = Build.SUPPORTED_ABIS.toList(),
            // The panel's own density: tekit can override the current one.
            densityDpi = DisplayMetrics.DENSITY_DEVICE_STABLE,
            languages = (0 until locales.size()).map { locales[it].language },
        )
    }

    private fun isZip(file: File): Boolean =
        file.inputStream().use { input ->
            val magic = ByteArray(ZIP_MAGIC.size)
            input.read(magic) == magic.size && magic.contentEquals(ZIP_MAGIC)
        }
}

private fun ZipFile.extract(entry: ZipEntry, target: File) {
    getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
}
