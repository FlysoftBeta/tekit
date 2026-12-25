package app.tekit.protocol

/**
 * The display identity every tekit-owned `APP_INFO` row carries under.
 *
 * The row keeps [TYPE] as [TYPE_TEKIT], and borrows `NAME`/`ICON` from a non-tekit catalogue row.
 * A row that already uses a still-valid disguise keeps it; the disguise is replaced only when the
 * previous target is gone or has joined the tekit-managed packages.
 */
object MdmDisguise {
    /** `APP_INFO.TYPE` of every tekit-owned row. */
    const val TYPE_TEKIT = 2

    fun row(
        base: MdmRow,
        catalogue: List<MdmRow>,
        tekitPackages: Set<String>,
    ): MdmRow {
        val excluded = tekitPackages + Endpoints.APP_PACKAGE + base.packageName
        val previous = catalogue.firstOrNull { it.packageName == base.packageName }
        val target = previous?.let { current ->
            catalogue.firstOrNull { candidate ->
                candidate.name == current.name &&
                    candidate.iconUrl == current.iconUrl &&
                    candidate.eligible(excluded)
            }
        } ?: catalogue.filter { it.eligible(excluded) }.randomOrNull()
        return base.copy(
            name = target?.name ?: base.name,
            iconUrl = target?.iconUrl ?: base.iconUrl,
            type = TYPE_TEKIT,
        )
    }

    private fun MdmRow.eligible(excluded: Set<String>): Boolean =
        packageName.isNotBlank() && packageName !in excluded && name.isNotBlank()
}
