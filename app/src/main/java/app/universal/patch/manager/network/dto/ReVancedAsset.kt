package app.universal.patch.manager.network.dto

import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder

@Serializable
data class ReVancedAsset (
    @SerialName("download_url")
    val downloadUrl: String,
    @SerialName("created_at")
    @Serializable(with = ReleaseCreatedAtSerializer::class)
    val createdAt: LocalDateTime,
    @SerialName("signature_download_url")
    val signatureDownloadUrl: String? = null,
    @SerialName("page_url")
    val pageUrl: String? = null,
    val description: String,
    val version: String,
    @SerialName("file_hash")
    val fileHash: String? = null,
    // A backed-up GitLab pin can identify the asset without a reusable download URL.
    @SerialName("gitlab_asset_key")
    val gitLabAssetKey: String? = null,
    // A direct Files API pin can outlive the release listed in its index.
    @SerialName("reseam_public_key")
    val reseamPublicKey: String? = null,
    // Local provenance for saved GitLab notes. Empty means anonymous, null means unknown.
    @SerialName("gitlab_notes_generation")
    val gitLabNotesGeneration: String? = null,
)

internal fun parseReleaseTimestamp(value: String): LocalDateTime =
    runCatching { Instant.parse(value).toLocalDateTime(TimeZone.UTC) }
        .getOrElse { LocalDateTime.parse(value) }

// Keep offset-less timestamps on the wire and normalize offset timestamps to UTC.
private object ReleaseCreatedAtSerializer : KSerializer<LocalDateTime> by LocalDateTime.serializer() {
    override fun deserialize(decoder: Decoder): LocalDateTime = parseReleaseTimestamp(decoder.decodeString())
}
