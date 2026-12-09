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
)

internal fun parseReleaseTimestamp(value: String): LocalDateTime =
    runCatching { Instant.parse(value).toLocalDateTime(TimeZone.UTC) }
        .getOrElse { LocalDateTime.parse(value) }

// Keep offset-less timestamps on the wire and normalize offset timestamps to UTC.
private object ReleaseCreatedAtSerializer : KSerializer<LocalDateTime> by LocalDateTime.serializer() {
    override fun deserialize(decoder: Decoder): LocalDateTime = parseReleaseTimestamp(decoder.decodeString())
}
