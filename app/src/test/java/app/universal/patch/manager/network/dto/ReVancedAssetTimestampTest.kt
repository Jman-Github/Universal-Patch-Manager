package app.universal.patch.manager.network.dto

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReVancedAssetTimestampTest {
    @Test
    fun releaseDatesWithOffsetsAreNormalizedToUtc() {
        val expected = LocalDateTime.parse("2026-11-03T12:13:45")

        assertEquals(expected, asset("2026-11-03T12:13:45").createdAt)
        assertEquals(expected, asset("2026-11-03T12:13:45Z").createdAt)
        assertEquals(expected, asset("2026-11-03T14:13:45+02:00").createdAt)
        assertEquals(expected, asset("2026-11-02T23:13:45-13:00").createdAt)
    }

    @Test
    fun encodingKeepsTheLocalDateTimeFormat() {
        val original = asset("2026-11-03T14:13:45+02:00")
        val encoded = Json.encodeToString(ReVancedAsset.serializer(), original)

        assertEquals(original, Json.decodeFromString<ReVancedAsset>(encoded))
        val encodedDate = Json.parseToJsonElement(encoded).jsonObject.getValue("created_at").jsonPrimitive.content
        assertEquals("2026-11-03T12:13:45", encodedDate)
    }

    @Test
    fun invalidTimestampsStillFail() {
        assertFailsWith<IllegalArgumentException> { asset("invalid") }
    }

    private fun asset(timestamp: String): ReVancedAsset = Json.decodeFromString(
        """{"download_url":"https://example.com/patches.rvp","created_at":"$timestamp","description":"","version":"v1.0.0"}"""
    )
}
