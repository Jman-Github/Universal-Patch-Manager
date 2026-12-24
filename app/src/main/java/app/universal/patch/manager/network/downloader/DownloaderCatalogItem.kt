package app.universal.patch.manager.network.downloader

/** The ID identifies a filename across tags. Only a unique selector can follow a rename. */
data class DownloaderCatalogItem(
    val id: String,
    val name: String,
    val version: String,
    val repoUrl: String,
    val assetSelector: String,
    val downloadUrl: String,
    val versionKey: String,
    val size: Long?,
    val hasSelectorSiblings: Boolean = false
)
