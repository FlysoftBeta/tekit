package app.tekit.install

import android.content.Context
import android.os.Build
import java.io.File

internal enum class SplitKind { ABI, DENSITY, LANGUAGE, OTHER }

/** The device facts that decide which configuration splits fit it. */
internal data class DeviceProfile(
    /** Most preferred first, as [Build.SUPPORTED_ABIS] lists them. */
    val abis: List<String>,
    val densityDpi: Int,
    /** Language codes of the user's locales, e.g. `zh`, `en`. */
    val languages: Set<String>,
)

/**
 * Names follow the bundle convention `config.<qualifier>` for configuration splits; anything else
 * is a feature split and is always selected. Of the configuration splits only the best ABI, the
 * density closest to the device's (higher wins a tie) and the user's languages are selected.
 */
internal object SplitDefaults {
    private val ABIS = setOf("armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64", "riscv64")
    private val DENSITIES = mapOf(
        "ldpi" to 120,
        "mdpi" to 160,
        "tvdpi" to 213,
        "hdpi" to 240,
        "xhdpi" to 320,
        "xxhdpi" to 480,
        "xxxhdpi" to 640,
    )
    private val LANGUAGE = Regex("[a-z]{2,3}(?:[-_].+)?")

    fun classify(context: Context, parts: List<Pair<File, String>>): List<LocalSplit> {
        val locales = context.resources.configuration.locales
        val device = DeviceProfile(
            abis = Build.SUPPORTED_ABIS.toList(),
            densityDpi = context.resources.displayMetrics.densityDpi,
            languages = (0 until locales.size()).map { locales[it].language }.toSet(),
        )
        return classify(parts, device)
    }

    fun classify(parts: List<Pair<File, String>>, device: DeviceProfile): List<LocalSplit> {
        val kinds = parts.map { (_, name) -> kindOf(name) }
        val qualifiers = parts.map { (_, name) -> name.substringAfter("config.") }

        val abiChoice = device.abis.firstOrNull { abi ->
            qualifiers.withIndex().any { (index, qualifier) ->
                kinds[index] == SplitKind.ABI && qualifier == abi.replace('-', '_')
            }
        }?.replace('-', '_')
        val densityChoice = qualifiers.withIndex()
            .filter { kinds[it.index] == SplitKind.DENSITY && it.value in DENSITIES }
            .minWithOrNull(
                compareBy<IndexedValue<String>> { kotlin.math.abs(DENSITIES.getValue(it.value) - device.densityDpi) }
                    .thenByDescending { DENSITIES.getValue(it.value) },
            )?.value

        return parts.mapIndexed { index, (file, name) ->
            val qualifier = qualifiers[index]
            val recommended = when (kinds[index]) {
                SplitKind.ABI -> qualifier == abiChoice
                SplitKind.DENSITY -> qualifier == densityChoice
                SplitKind.LANGUAGE -> qualifier.split('-', '_').first() in device.languages
                SplitKind.OTHER -> true
            }
            LocalSplit(file, name, kinds[index], file.length(), recommended)
        }.sortedWith(compareBy<LocalSplit> { it.kind }.thenBy { it.name })
    }

    private fun kindOf(name: String): SplitKind {
        if (!name.startsWith("config.")) return SplitKind.OTHER
        val qualifier = name.removePrefix("config.")
        return when {
            qualifier in ABIS -> SplitKind.ABI
            qualifier in DENSITIES -> SplitKind.DENSITY
            LANGUAGE.matches(qualifier) -> SplitKind.LANGUAGE
            else -> SplitKind.OTHER
        }
    }
}
