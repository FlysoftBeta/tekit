package app.tekit.daemon.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmDisguise
import app.tekit.protocol.MdmRow

/**
 * The high-level derivation of tekit-owned catalogue rows.
 *
 * The catalogue itself stays a plain APP_INFO CRUD surface; disguising, the fixed tekit type and the
 * current managed/MDM-scope package set live here. A row keeps its previous disguise while that
 * target is still an eligible catalogue entry, and is re-disguised when the target disappears or
 * joins the tekit-managed packages.
 */
internal class MdmOwnedRows(private val catalog: MdmCatalog) {
    @Volatile
    private var tekitPackages: Set<String> = setOf(Endpoints.APP_PACKAGE)

    fun updateTekitPackages(packages: Collection<String>) {
        tekitPackages = (packages + Endpoints.APP_PACKAGE)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
    }

    fun row(base: MdmRow, packages: Set<String> = tekitPackages): MdmRow =
        MdmDisguise.row(base, catalog.queryAll(), packages)

    fun write(base: MdmRow, packages: Set<String> = tekitPackages): MdmRow {
        val row = row(base, packages)
        catalog.upsert(row)
        return row
    }
}
