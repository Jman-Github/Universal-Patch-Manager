package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.isSameRelease
import app.universal.patch.manager.domain.bundles.matchesPublicEntry
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The repository holds its history mutex across each read, merge and write. */
internal class BundleChangelogStore(
    directory: File,
    private val publish: (File, String, Int) -> Unit = ::writeBundleCacheFile
) {
    private val history = directory.resolve("changelog_history.json")
    private val legacyIdentity = directory.resolve("changelog_history_identity.txt")

    @Serializable
    private data class Record(val identity: String?, val entries: List<PatchBundleChangelogEntry>)

    fun read(identity: String?): List<PatchBundleChangelogEntry> = runCatching {
        if (!history.isFile) return emptyList()
        val text = history.readText()
        if (text.trimStart().startsWith('[')) {
            // Old records stored their owner separately. Never adopt an unidentified list.
            if (identity.isNullOrBlank() || legacyIdentity.readText().trim() != identity) return emptyList()
            json.decodeFromString<List<PatchBundleChangelogEntry>>(text)
        } else {
            val record = json.decodeFromString<Record>(text)
            if (record.identity == identity) return record.entries
            // Only a credential change for the same endpoint and channel can carry public notes forward.
            val scope = historyScope(record.identity) ?: return emptyList()
            if (scope != historyScope(identity)) return emptyList()
            record.entries.filter { it.gitLabNotesPublic == true }
        }
    }.getOrDefault(emptyList())

    fun restore(identity: String?, entries: List<PatchBundleChangelogEntry>, limit: Int): Boolean {
        if (entries.isEmpty()) return false
        val current = read(identity)
        // A public backup can confirm identical content but cannot replace different local notes.
        val updated = if (identity != null && entries.all { it.gitLabNotesPublic == true }) {
            val local = current.filter { it.gitLabNotesPublic != true }
            val portable = entries.filterNot { entry ->
                local.any { it.isSameRelease(entry) && !it.matchesPublicEntry(entry) }
            }
            mergePatchBundleChangelogs(current, portable, limit)
        } else {
            mergePatchBundleChangelogs(emptyList(), entries, limit)
        }
        if (current == updated) return false
        write(identity, updated)
        return read(identity) == updated
    }

    fun write(identity: String?, entries: List<PatchBundleChangelogEntry>) {
        if (entries.isEmpty()) return clear()
        // Publish both fields in the same atomic move. A failed update leaves the old pair intact.
        runCatching {
            publish(history, json.encodeToString(Record(identity, entries)), Int.MAX_VALUE)
            legacyIdentity.delete()
        }
    }

    fun clear() {
        runCatching { history.delete() }
        runCatching { legacyIdentity.delete() }
    }

    private companion object {
        private val scopedIdentity = Regex("""(.+\|history\|channel=(?:RELEASE|PRERELEASE|LATEST))(?:\|credential=[A-Za-z0-9-]+)?""")
        fun historyScope(identity: String?) = identity?.let { scopedIdentity.matchEntire(it)?.groupValues?.get(1) }
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
