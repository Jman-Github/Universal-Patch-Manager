package app.universal.patch.manager.util

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Utility helpers for working with filenames.
 */
object FilenameUtils {
    private val logTimestampFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    fun logTimestamp(): String = LocalDateTime.now().format(logTimestampFormatter)

    fun timestampedLogFileName(prefix: String): String =
        "${sanitize(prefix).ifBlank { "log" }}-log-${logTimestamp()}.txt"

    /**
     * Sanitize a string so it can safely be used as part of a filename.
     */
    fun sanitize(segment: String, keepScripts: Boolean = false): String {
        if (segment.isEmpty()) return ""
        val normalized = if (keepScripts) java.text.Normalizer.normalize(segment, java.text.Normalizer.Form.NFC) else segment
        val raw = buildString(normalized.length) {
            normalized.codePoints().forEach { code ->
                when {
                    code == '\''.code || code == '"'.code || code == '`'.code -> Unit
                    code in '0'.code..'9'.code || code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code ||
                        code == '-'.code || code == '_'.code || code == '.'.code -> appendCodePoint(code)
                    keepScripts && (Character.isLetterOrDigit(code) || Character.getType(code) in
                        Character.NON_SPACING_MARK.toInt()..Character.COMBINING_SPACING_MARK.toInt()) -> appendCodePoint(code)
                    else -> append('_')
                }
            }
        }

        return raw
            .replace(Regex("[_]{2,}"), "_")
            .replace(Regex("[-]{2,}"), "-")
            .trim('_', '-')
    }
}
