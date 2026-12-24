package app.universal.patch.manager.util

import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import java.security.MessageDigest

internal const val SAVED_APP_ENTRY_DELIMITER = "__bundle_"
private const val UNSPECIFIED_SAVED_APP_VERSION = "unspecified"

fun buildSavedAppVariantIdentity(
    appVersion: String,
    selectionPayload: PatchProfilePayload?,
    patchSelection: PatchSelection = emptyMap(),
    useMount: Boolean?,
    includeVersions: Boolean = true
): String {
    val normalizedVersion = appVersion.ifBlank { UNSPECIFIED_SAVED_APP_VERSION }
    val patchMode = when (useMount) {
        true -> "mount"
        false -> "standard"
        null -> "unknown"
    }
    val canonicalBundles = selectionPayload?.bundles
        ?.takeIf { it.isNotEmpty() }
        ?.sortedBy { it.bundleUid }
        ?.joinToString(separator = ";") { bundle ->
            buildString {
                append("uid=")
                append(bundle.bundleUid)
                if (includeVersions) {
                    append("|version=")
                    append(bundle.version.orEmpty())
                }
                append("|patches=")
                append(bundle.patches.sorted().joinToString(separator = ","))
                append("|options=")
                append(canonicalizeBundleOptions(bundle.options))
            }
        }
        ?: patchSelection.toSortedMap().entries.joinToString(separator = ";") { (uid, patches) ->
            val patchIds = patches.sorted().joinToString(separator = ",")
            if (includeVersions) "uid=$uid|patches=$patchIds" else "uid=$uid|patches=$patchIds|options=none"
        }.ifBlank { "none" }

    val configuration = "patchMode=$patchMode;$canonicalBundles"
    return if (includeVersions) "appVersion=$normalizedVersion;$configuration" else configuration
}

private fun canonicalizeBundleOptions(
    options: Map<String, Map<String, Option.SerializedValue>>
): String {
    if (options.isEmpty()) return "none"
    return options.toSortedMap().entries.joinToString(separator = "&") { (patchName, values) ->
        val canonicalValues = values.toSortedMap().entries.joinToString(separator = ",") { (key, value) ->
            "$key=${value.toJsonString()}"
        }
        "$patchName{$canonicalValues}"
    }
}

fun buildSavedAppEntryKey(packageName: String, variantIdentity: String): String {
    val canonical = variantIdentity.ifBlank { "none" }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray())
        .joinToString(separator = "") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
        .take(12)
    return "$packageName$SAVED_APP_ENTRY_DELIMITER$digest"
}

fun savedAppBasePackage(entryKey: String): String =
    entryKey.substringBefore(SAVED_APP_ENTRY_DELIMITER)

fun isSavedAppEntryForPackage(entryKey: String, packageName: String): Boolean =
    entryKey == packageName || savedAppBasePackage(entryKey) == packageName
