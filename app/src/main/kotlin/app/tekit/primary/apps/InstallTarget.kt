package app.tekit.primary.apps

internal enum class InstallTarget {
    MANAGED_PROFILE,
    MAIN_USER,
}

internal data class PackageVersion(val name: String, val code: Long)
