package app.tekit.primary.apps

import java.util.Locale

/** What the configuration splits of a bundle are matched against. */
internal data class DeviceTraits(
    /** `Build.SUPPORTED_ABIS`, the preferred ABI first. */
    val abis: List<String>,
    val densityDpi: Int,
    /** The languages of the system locales. */
    val languages: List<String>,
)

/** One APK of a bundle: its zip entry and what its manifest declares. */
internal data class BundleApk(val entry: String, val manifest: ApkManifest)

/** What a split adds to the app, in the order the groups are shown. */
internal enum class SplitKind { FEATURE, ABI, DENSITY, LANGUAGE, OTHER }

/** One split of a bundle as the user can choose it. */
internal data class Split(
    /** The `split` attribute, unique in the bundle. */
    val name: String,
    val kind: SplitKind,
    /** The feature a configuration split belongs to; empty for the base and for a feature itself. */
    val owner: String,
    /** The configuration, such as `arm64_v8a`, `xhdpi` or `zh`; the name of a feature. */
    val qualifier: String,
    /** False only for an ABI this device cannot run. */
    val supported: Boolean = true,
) {
    /** The density of a [SplitKind.DENSITY] split. */
    val densityDpi: Int? get() = SplitSelection.DENSITIES[qualifier]
}

/** The splits of one bundle with the [defaults] for this device, both as split names. */
internal class SplitPlan(val splits: List<Split>, val defaults: Set<String>) {
    private val names = splits.map { it.name }.toSet()

    /**
     * The selection after the user tapped [name]. A feature and its configuration splits depend on
     * each other: dropping the feature drops them, choosing the feature adds its default ones, and
     * choosing one of them adds the feature.
     */
    fun toggle(selected: Set<String>, name: String): Set<String> {
        val split = splits.first { it.name == name }
        val owned = splits.filter { it.owner == name }.map { it.name }.toSet()
        return when {
            name in selected -> selected - name - owned
            split.owner in names -> selected + name + split.owner
            else -> selected + name + (owned intersect defaults)
        }
    }

    /**
     * The kinds of which the base or a selected feature offers splits, but none this device can use
     * is selected. Without its native code or its bitmaps the app may not run.
     */
    fun missing(selected: Set<String>): Set<SplitKind> =
        splits
            .filter { it.kind == SplitKind.ABI || it.kind == SplitKind.DENSITY }
            .filter { it.owner !in names || it.owner in selected }
            .groupBy { it.kind to it.owner }
            .filterValues { offered -> offered.none { it.supported && it.name in selected } }
            .keys.map { it.first }.toSet()

    companion object {
        /** A plain APK. */
        val NONE = SplitPlan(emptyList(), emptySet())
    }
}

/**
 * Classifies the APKs of one bundle and chooses the ones this device installs by default.
 *
 * Configuration splits are named `config.<qualifier>` or `<feature>.config.<qualifier>`; every other
 * split is a feature. The defaults are:
 * - every feature;
 * - one ABI for the whole bundle, because a process runs only one: the first supported one that the
 *   base and all features offer, else the first one offered at all;
 * - one density per base or feature: the lowest that is not below the device's, else the highest;
 * - the languages of the system locales, and those the installed version already has;
 * - every qualifier of another kind, because leaving it out could leave the app without resources.
 */
internal object SplitSelection {
    /** The only APK without a split name; refuses a bundle that is not exactly one app. */
    fun base(apks: List<BundleApk>): BundleApk {
        val bases = apks.filter { it.manifest.split == null }
        val base = when (bases.size) {
            0 -> throw InstallPackageException("安装包中没有 base APK")
            1 -> bases.single()
            else -> throw InstallPackageException("安装包中有多个独立的 APK，无法确定要安装哪一个")
        }
        apks.firstOrNull { it.manifest.packageName != base.manifest.packageName }?.let { other ->
            throw InstallPackageException(
                "安装包中混有不同应用：${base.manifest.packageName}、${other.manifest.packageName}",
            )
        }
        apks.groupBy { it.manifest.split }.entries.firstOrNull { it.value.size > 1 }?.let {
            throw InstallPackageException("安装包中有重复的分片 ${it.key}")
        }
        return base
    }

    /** [names] are the bundle's split names, [installed] those of the installed version. */
    fun plan(
        names: List<String>,
        device: DeviceTraits,
        installed: Set<String> = emptySet(),
    ): SplitPlan {
        val abis = device.abis.map { it.replace('-', '_') }
        val splits = names.map { classify(it, abis) }.sortedWith(
            compareBy({ it.kind }, { it.owner }, { it.densityDpi ?: 0 }, { it.qualifier }),
        )
        val abi = chooseAbi(splits.filter { it.kind == SplitKind.ABI }, abis)
        val densities = splits
            .filter { it.kind == SplitKind.DENSITY }
            .groupBy { it.owner }
            .values.map { chooseDensity(it, device.densityDpi) }
        val languages = device.languages.map(::normalizedLanguage).toSet() +
            installed.map { classify(it, abis) }
                .filter { it.kind == SplitKind.LANGUAGE }
                .map { normalizedLanguage(it.qualifier) }
        val defaults = splits.filter { split ->
            when (split.kind) {
                SplitKind.FEATURE, SplitKind.OTHER -> true
                SplitKind.ABI -> split.qualifier == abi
                SplitKind.DENSITY -> split in densities
                SplitKind.LANGUAGE -> normalizedLanguage(split.qualifier) in languages
            }
        }
        return SplitPlan(splits, defaults.map { it.name }.toSet())
    }

    private fun classify(name: String, abis: List<String>): Split {
        val match = CONFIG.matchEntire(name)
            ?: return Split(name, SplitKind.FEATURE, owner = "", qualifier = name)
        val qualifier = match.groupValues[2].lowercase(Locale.ROOT)
        val kind = when {
            qualifier in ABIS -> SplitKind.ABI
            qualifier in DENSITIES -> SplitKind.DENSITY
            qualifier !in TEXTURES && LANGUAGE.matches(qualifier) -> SplitKind.LANGUAGE
            else -> SplitKind.OTHER
        }
        return Split(
            name = name,
            kind = kind,
            owner = match.groupValues[1],
            qualifier = qualifier,
            supported = kind != SplitKind.ABI || qualifier in abis,
        )
    }

    private fun chooseAbi(splits: List<Split>, abis: List<String>): String? {
        if (splits.isEmpty()) return null
        val offers = splits.groupBy({ it.owner }, { it.qualifier }).values
        return abis.firstOrNull { abi -> offers.all { abi in it } }
            ?: abis.firstOrNull { abi -> offers.any { abi in it } }
            ?: throw InstallPackageException(
                "安装包不支持此设备的处理器架构：包内为 " +
                    "${offers.flatten().distinct().sorted().joinToString()}，" +
                    "设备为 ${abis.joinToString()}",
            )
    }

    private fun chooseDensity(offered: List<Split>, deviceDpi: Int): Split {
        val sorted = offered.sortedBy { DENSITIES.getValue(it.qualifier) }
        return sorted.firstOrNull { DENSITIES.getValue(it.qualifier) >= deviceDpi } ?: sorted.last()
    }

    /** `Locale` maps an obsolete code (`iw`, `in`, `ji`) and its replacement to one value. */
    @Suppress("DEPRECATION")
    private fun normalizedLanguage(qualifier: String): String =
        Locale(qualifier.substringBefore('_').substringBefore('-')).language

    private val CONFIG = Regex("""(?:(.+)\.)?config\.([^.]+)""")
    private val LANGUAGE = Regex("""[a-z]{2,3}(?:[_-].+)?""")

    /** Texture formats that look like a language code. */
    private val TEXTURES = setOf("atc")
    private val ABIS = setOf(
        "armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64", "riscv64",
    )
    val DENSITIES = mapOf(
        "ldpi" to 120,
        "mdpi" to 160,
        "tvdpi" to 213,
        "hdpi" to 240,
        "xhdpi" to 320,
        "xxhdpi" to 480,
        "xxxhdpi" to 640,
    )
}
