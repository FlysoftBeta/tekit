package app.tekit.protocol

/** The fixed type and the package-based target selection of a tekit-owned `APP_INFO` row. */
object MdmDisguise {
    /** `APP_INFO.TYPE` of every tekit-owned row. */
    const val TYPE_TEKIT = 2

    /** A non-tekit catalogue row that [ownerPackage] may use as its disguise. */
    fun select(
        ownerPackage: String,
        catalogue: List<MdmRow>,
        excludedPackages: Set<String>,
    ): MdmRow? = catalogue.filter { candidate ->
        candidate.packageName.isNotBlank() &&
            candidate.packageName != Endpoints.APP_PACKAGE &&
            candidate.packageName != ownerPackage &&
            candidate.packageName !in excludedPackages &&
            candidate.name.isNotBlank()
    }.randomOrNull()

    /** Applies the cached display identity and the fixed tekit type to one owned row. */
    fun apply(base: MdmRow, name: String, iconUrl: String?): MdmRow =
        base.copy(name = name, iconUrl = iconUrl, type = TYPE_TEKIT)
}
