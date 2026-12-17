package app.universal.patch.manager.patcher.patch

internal class BundleMetadata(
    val type: PatchBundleType,
    val entries: List<Map<String, Any?>>,
    val catalogName: String? = null,
) {
    val patches = entries.map { PatchInfo.fromMorpheMetadata(it,
        preserveDouble = type == PatchBundleType.MORPHE || type == PatchBundleType.RESEAM,
        morpheSelectionIds = type == PatchBundleType.MORPHE) }

    init {
        if (type == PatchBundleType.MORPHE) {
            for (rows in patches.indices.groupBy { patches[it].name }.values) {
                require(rows.size == 1 || disjointLegacyPackages(rows)) {
                    "This bundle has same-name patches. Update the Morphe runtime to select them safely."
                }
            }
        }
    }

    // Older runtimes filter by package before resolving names. Versions and builds alone cannot disambiguate them.
    private fun disjointLegacyPackages(rows: List<Int>): Boolean {
        val seen = mutableSetOf<String>()
        for (index in rows) {
            val row = entries[index]
            if (row["selectionId"] != null) return false
            val targets = row["compatiblePackages"] as? List<*> ?: return false
            val packages = targets.mapTo(mutableSetOf()) { target ->
                val name = (target as? Map<*, *>)?.get("packageName") as? String ?: return false
                name.takeIf { it.isNotBlank() } ?: return false
            }
            if (packages.isEmpty() || !packages.all(seen::add)) return false
        }
        return true
    }
}

@Suppress("UNCHECKED_CAST")
internal fun bundleMetadataEntries(value: Any?): List<Map<String, Any?>> =
    (value as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
