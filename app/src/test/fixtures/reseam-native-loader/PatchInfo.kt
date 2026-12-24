package app.universal.patch.manager.patcher.patch

class PatchInfo(val name: String) {
    companion object {
        fun fromMorpheMetadata(metadata: Map<String, Any?>, preserveDouble: Boolean, morpheSelectionIds: Boolean = false) =
            PatchInfo(metadata["name"] as String)
    }
}
