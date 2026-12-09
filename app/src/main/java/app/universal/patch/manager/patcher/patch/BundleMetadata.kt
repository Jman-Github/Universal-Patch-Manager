package app.universal.patch.manager.patcher.patch

internal class BundleMetadata(
    val type: PatchBundleType,
    val entries: List<Map<String, Any?>>,
    val catalogName: String? = null,
) {
    val patches = entries.map { PatchInfo.fromMorpheMetadata(it, preserveDouble = type == PatchBundleType.RESEAM) }
}

@Suppress("UNCHECKED_CAST")
internal fun bundleMetadataEntries(value: Any?): List<Map<String, Any?>> =
    (value as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
