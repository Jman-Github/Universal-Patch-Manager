package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.ExternalBundleMetadata
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.RegistryJsonPublisher
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettingsStore
import app.universal.patch.manager.domain.bundles.discoveryManifestEndpoint
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.hydratedJsonHistory
import app.universal.patch.manager.domain.bundles.migratedJsonHistory
import app.universal.patch.manager.domain.bundles.isForeignGitHubPage
import app.universal.patch.manager.domain.bundles.isSameRelease
import app.universal.patch.manager.domain.bundles.numericDiscoverySource
import app.universal.patch.manager.domain.bundles.registryBundleIconSource
import app.universal.patch.manager.domain.bundles.registryBundleQuery
import app.universal.patch.manager.domain.bundles.registryJsonPublisher
import app.universal.patch.manager.domain.bundles.sameDiscoveryRepository
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.matchesPublicEntry
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The repository holds its history mutex across each read, merge and write. */
internal class BundleChangelogStore(
    private val directory: File,
    private val publish: (File, String, Int) -> Unit = ::writeBundleCacheFile
) {
    private val history = directory.resolve("changelog_history.json")
    private val legacyIdentity = directory.resolve("changelog_history_identity.txt")

    @Serializable
    private data class Record(
        val identity: String?,
        val entries: List<PatchBundleChangelogEntry>,
        val migratedIdentity: String? = null,
        val retiredEndpoint: String? = null,
        val migrationUid: Int? = null,
        // Keep the just-downloaded release across backup retries until another refresh.
        val importedVersion: String? = null,
        // Preserve migrated Discovery rows when a later backup restores older notes.
        val preservedEntries: List<PatchBundleChangelogEntry> = emptyList(),
        // Keep the verified Discovery publisher across reverse migration sidecar removal.
        val discoveryPublisherProof: String? = null
    )

    fun read(identity: String?): List<PatchBundleChangelogEntry> =
        filteredEntries(identity, readRecord(identity))

    fun filteredEntries(
        identity: String?, entries: List<PatchBundleChangelogEntry>
    ): List<PatchBundleChangelogEntry> = publisherEntries(directory, identity, entries)

    private fun readRecord(
        identity: String?,
        onImportedRelease: (String) -> Unit = {},
        onPreservedEntries: (List<PatchBundleChangelogEntry>) -> Unit = {}
    ): List<PatchBundleChangelogEntry> = runCatching {
        if (!history.isFile) return emptyList()
        val text = history.readText()
        if (text.trimStart().startsWith('[')) {
            // Old records stored their owner separately. Never adopt an unidentified list.
            if (identity.isNullOrBlank()) return emptyList()
            val previous = legacyIdentity.readText().trim()
            val entries = json.decodeFromString<List<PatchBundleChangelogEntry>>(text)
            if (matchesIdentity(previous, identity)) entries else hydratedHistory(previous, identity, entries)
        } else {
            val record = json.decodeFromString<Record>(text)
            if (identity != null && identity == record.identity) record.importedVersion?.let(onImportedRelease)
            if (matchesIdentity(record.identity, identity) ||
                (identity != null && record.migratedIdentity == identity)
            ) {
                onPreservedEntries(record.preservedEntries)
                return record.entries
            }
            if (discoveryEndpoint(identity) != null) return hydratedHistory(record.identity, identity, record.entries)
            // Only a credential change for the same endpoint and channel can carry public notes forward.
            val scope = historyScope(record.identity) ?: return emptyList()
            if (scope != historyScope(identity)) return hydratedHistory(record.identity, identity, record.entries)
            record.entries.filter { it.gitLabNotesPublic == true }
        }
    }.getOrDefault(emptyList())

    fun restore(identity: String?, entries: List<PatchBundleChangelogEntry>, limit: Int): Boolean {
        val accepted = filteredEntries(identity, entries)
        if (accepted.isEmpty()) return false
        var importedVersion: String? = null
        var preservedEntries: List<PatchBundleChangelogEntry> = emptyList()
        val current = filteredEntries(identity, readRecord(identity, onImportedRelease = {
            importedVersion = it
        }, onPreservedEntries = {
            preservedEntries = it
        }))
        val downloaded = current.singleOrNull { it.version == importedVersion }
        val preservedCurrent = current.filter { entry -> preservedEntries.any { it.isSameRelease(entry) } }
        val protected = preservedCurrent + listOfNotNull(downloaded)
        // A public backup can confirm identical content but cannot replace different local notes.
        val updated = if (identity != null && accepted.all { it.gitLabNotesPublic == true }) {
            val local = current.filter { it.gitLabNotesPublic != true }
            val portable = accepted.filterNot { entry ->
                local.any { it.isSameRelease(entry) && !it.matchesPublicEntry(entry) } ||
                    preservedCurrent.any { it.isSameRelease(entry) && !it.matchesPublicEntry(entry) } ||
                    (downloaded != null && downloaded.isSameRelease(entry))
            }
            mergePatchBundleChangelogs(current, portable, limit)
        } else {
            // A partially rejected backup cannot replace the entire local history.
            val retained = if (accepted.size == entries.size) {
                protected.filterIndexed { index, entry ->
                    protected.take(index).none { it.isSameRelease(entry) }
                }
            } else current
            // A stale backup of the same release must not replace its freshly downloaded or migrated notes.
            val incoming = accepted.filterNot { entry -> protected.any { it.isSameRelease(entry) } }
            mergePatchBundleChangelogs(retained, incoming, limit)
        }
        if (current == updated) return false
        write(identity, updated, importedVersion)
        return read(identity) == updated
    }

    // A verified reverse migration keeps the legacy channel identity readable. The
    // source record is only moved after Room commits the legacy pin.
    fun handOffDiscoveryHistory(previousIdentity: String?, identity: String?): Boolean {
        if (previousIdentity == null || identity == null || previousIdentity == identity) return false
        val entries = filteredEntries(previousIdentity, readRecord(previousIdentity))
        if (entries.isEmpty()) return false
        val current = filteredEntries(identity, readRecord(identity))
        val merged = if (current.isEmpty()) entries else mergePatchBundleChangelogs(current, entries, Int.MAX_VALUE)
        val targetEndpoint = historyScope(identity)?.substringBeforeLast("|history|channel=")
        val previousEndpoint = historyEndpoint(previousIdentity)
        val metadata = ExternalBundleMetadataStore.read(directory)
        val provenance = metadata == null || (targetEndpoint != null && previousEndpoint != null &&
            metadataProvesLegacyJson(targetEndpoint, metadata) &&
            metadata.numericMigration?.let {
                it.legacyEndpoint == targetEndpoint && it.registryEndpoint == previousEndpoint
            } == true)
        // Validate the previous publisher before touching the target record. Named
        // reverse targets still retire the old writer even without a numeric proof.
        if (!provenance || proofPublisher(previousIdentity) == null) return false
        val numericTarget = targetEndpoint?.let(::legacyDiscoveryEndpoint)?.bundleId != null
        val proof = previousIdentity.takeIf { numericTarget && targetEndpoint != previousEndpoint }
        val retiredEndpoint = previousEndpoint?.takeIf { it != targetEndpoint }
        write(identity, merged, preservedEntries = entries,
            discoveryPublisherProof = proof, retiredEndpoint = retiredEndpoint)
        return read(identity).isNotEmpty()
    }

    // Keep the original key readable if publishing the metadata or Room endpoint fails.
    // Only a write under the new key may retire the old one.
    suspend fun prepareDiscoveryMigration(
        source: ExternalGraphqlPatchBundle, endpoint: String, saved: ExternalBundleMetadata
    ) {
        val target = source.migratedHistoryIdentity(endpoint, saved) ?: return
        val previous = source.changelogHistoryIdentity()
        val entries = read(previous)
        if (entries.isEmpty()) return
        publish(history, json.encodeToString(Record(previous, entries, target, migrationUid = source.uid)), Int.MAX_VALUE)
        check(read(target) == entries) { "Could not publish migrated Discovery history" }
        legacyIdentity.delete()
    }

    // Preparation can survive a cancelled or failed metadata write. In that case
    // the old endpoint still owns the rows and its next write drops the alias.
    private fun canResumeLegacyWrites(endpoint: String, record: Record): Boolean {
        if (legacyDiscoveryEndpoint(endpoint) == null) return false
        val saved = ExternalBundleMetadataStore.read(directory) ?: return false
        // Ordinary refreshes also use the registry. Only writeMigration publishes this pair.
        val migration = saved.numericMigration ?: return true
        return migration.legacyEndpoint != endpoint || migration.registryEndpoint != discoveryEndpoint(record.migratedIdentity) ||
            (record.migrationUid != null && migration.uid != record.migrationUid)
    }

    private fun hydratedHistory(
        previous: String?, identity: String?, entries: List<PatchBundleChangelogEntry>
    ): List<PatchBundleChangelogEntry> {
        if (previous == null || identity == null) return emptyList()
        val endpoint = discoveryEndpoint(identity)
        // The sidecar can switch the reader to GraphQL before Room changes the endpoint.
        // Translate the JSON key only when the reader has moved to the registry.
        val (key, rows) = if (endpoint != null && previous.startsWith("$endpoint|history|channel=")) {
            previous to entries
        } else migratedJsonHistory(previous, entries) ?: (previous to entries)
        if (endpoint == null) return if (identity == key) rows else emptyList()
        if (!key.startsWith("$endpoint|history|channel=")) return emptyList()
        return ExternalBundleMetadataStore.read(directory)
            ?.hydratedJsonHistory(endpoint, key, identity, rows).orEmpty()
    }

    private fun retiredJson(identity: String?): Boolean {
        val scope = historyScope(identity) ?: return false
        val metadata = ExternalBundleMetadataStore.read(directory) ?: return false
        val settings = RepositoryBundleSettingsStore.read(directory)
        if (!settings.useSpecificVersion) return true
        val endpoint = scope.substringBeforeLast("|history|channel=", missingDelimiterValue = "")
        val channel = scope.substringAfterLast("|history|channel=", missingDelimiterValue = "")
        if (endpoint.isEmpty() || channel !in listOf("RELEASE", "PRERELEASE", "LATEST")) return true
        fun githubKey(url: String?): Boolean {
            val match = Regex("""(?i:https?://github\.com)/([A-Za-z0-9-]+)/([^/]+)/?""")
                .matchEntire(url ?: return false) ?: return false
            val name = match.groupValues[2].removeSuffix(".git")
            return name.isNotEmpty() && name != "." && name != ".." &&
                !name.endsWith(".git", ignoreCase = true) &&
                name.matches(Regex("[A-Za-z0-9_.-]+"))
        }
        fun endpointChannel(): String? {
            val query = registryBundleQuery(endpoint)
            if (query == null) {
                val legacy = discoveryManifestEndpoint(endpoint) ?: return null
                if (!legacy.hasChannel || !githubKey(legacy.sourceUrl)) return null
                return when (legacy.prerelease) {
                    true -> "PRERELEASE"
                    false -> "RELEASE"
                    null -> "LATEST"
                }
            }
            val url = runCatching { java.net.URI(endpoint.trim()) }.getOrNull() ?: return null
            if (!url.scheme.equals("https", true) || (url.port != -1 && url.port != 443) ||
                url.userInfo != null || query.ambiguous || !githubKey(query["source_url"]?.trim())
            ) return null
            return when (query["channel"]?.trim()?.lowercase()) {
                "stable", "release" -> "RELEASE"
                "prerelease", "dev" -> "PRERELEASE"
                "any", "latest" -> "LATEST"
                else -> null
            }
        }
        val settingsChannel = when {
            settings.useLatest -> "LATEST"
            settings.usePrereleases -> "PRERELEASE"
            else -> "RELEASE"
        }
        if (channel != (endpointChannel() ?: settingsChannel)) return true
        return !metadataProvesLegacyJson(endpoint, metadata)
    }

    fun write(
        identity: String?,
        entries: List<PatchBundleChangelogEntry>,
        importedVersion: String? = null,
        preservedEntries: List<PatchBundleChangelogEntry>? = null,
        discoveryPublisherProof: String? = null,
        retiredEndpoint: String? = null
    ) {
        // The sidecar can already be durable while the repository still exposes the JSON source.
        val metadata = ExternalBundleMetadataStore.read(directory)
        if (retiredJson(identity)) return
        val pinnedSidecar = metadata != null && historyScope(identity) != null
        // A suspended legacy request can finish after either half of the Room handoff.
        // Remember its endpoint even after the new key has replaced the read alias.
        val endpoint = historyEndpoint(identity)
        val stored = if (history.isFile) runCatching {
            json.decodeFromString<Record>(history.readText())
        }.getOrNull() else null
        val record = if (endpoint != null) stored else null
        val retained = stored?.takeIf { it.identity == identity }
        val derivedRetired = if (record?.migratedIdentity != null) {
            historyEndpoint(record.identity)?.takeUnless { it == endpoint &&
                (pinnedSidecar || canResumeLegacyWrites(it, record)) }
        } else record?.retiredEndpoint
        val inheritedRetired = if (endpoint == null) retained?.retiredEndpoint else null
        val retired = retiredEndpoint ?: derivedRetired ?: inheritedRetired
        if (retired != null && retired == endpoint && (!pinnedSidecar || record?.migratedIdentity == null)) {
            return
        }
        if (entries.isEmpty()) return clear()
        val keptPreserved = (preservedEntries ?: storedPreservedEntries(identity))
            .filter { preserved -> entries.any { it.isSameRelease(preserved) } }
        val proof = (discoveryPublisherProof ?: retained?.discoveryPublisherProof)
            ?.takeIf { proofPublisher(it) != null }
        // Publish both fields in the same atomic move. A failed update leaves the old pair intact.
        runCatching {
            val effectiveRetired = if (pinnedSidecar && retired == endpoint) null else retired
            val data = Record(identity, entries, retiredEndpoint = effectiveRetired,
                importedVersion = importedVersion?.takeIf { version -> entries.any { it.version == version } },
                preservedEntries = keptPreserved, discoveryPublisherProof = proof)
            publish(history, json.encodeToString(data), Int.MAX_VALUE)
            legacyIdentity.delete()
        }
    }

    private fun storedPreservedEntries(identity: String?): List<PatchBundleChangelogEntry> {
        if (identity == null || !history.isFile) return emptyList()
        val text = runCatching { history.readText() }.getOrNull() ?: return emptyList()
        if (text.trimStart().startsWith('[')) return emptyList()
        val record = runCatching { json.decodeFromString<Record>(text) }.getOrNull() ?: return emptyList()
        return if (record.identity == identity || record.migratedIdentity == identity) {
            record.preservedEntries
        } else emptyList()
    }

    fun clear() {
        runCatching { history.delete() }
        runCatching { legacyIdentity.delete() }
    }

    companion object {
        fun publisherEntries(
            identity: String?, entries: List<PatchBundleChangelogEntry>
        ): List<PatchBundleChangelogEntry> = publisherEntries(null, identity, entries)

        internal fun publisherEntries(
            directory: File?, identity: String?, entries: List<PatchBundleChangelogEntry>
        ): List<PatchBundleChangelogEntry> {
            if (entries.isEmpty()) return entries
            discoveryPublisher(identity)?.let { publisher ->
                // A matching sidecar does not prove where the old GitHub backfill came from.
                // Keep summaries and unattributed bodies, but never merge a known mirror's body.
                return entries.filterNot { it.hasReleaseBody && publisher.isForeignGitHubPage(it.pageUrl) }
            }
            val scope = historyScope(identity) ?: return entries
            val endpoint = scope.substringBeforeLast("|history|channel=")
            val publisher = registryJsonPublisher(endpoint) ?: return entries
            val sidecarPublisher = if (publisher.sourceUrl == null && directory != null) {
                numericJsonPublisher(directory, endpoint)
            } else null
            val proofPublisher = if (publisher.sourceUrl == null && directory != null && sidecarPublisher == null) {
                persistedDiscoveryPublisher(directory, identity, endpoint)
            } else null
            val selected = sidecarPublisher ?: proofPublisher ?: publisher
            if (selected.sourceUrl != null) {
                return entries.filterNot { selected.isForeignGitHubPage(it.pageUrl) }
            }
            // A numeric manifest never identifies a publisher. Older tag lookups could
            // use the download mirror while keeping a missing or unrelated page URL.
            return entries.filterNot {
                (selected.sourceUrl == null && it.hasReleaseBody) || selected.isForeignGitHubPage(it.pageUrl)
            }
        }

        private fun persistedDiscoveryPublisher(
            directory: File, identity: String?, endpoint: String
        ): RegistryJsonPublisher? {
            if (identity == null || legacyDiscoveryEndpoint(endpoint)?.bundleId == null) return null
            if (ExternalBundleMetadataStore.read(directory) != null) return null
            val record = storedRecord(directory) ?: return null
            if (record.identity != identity) return null
            val proof = record.discoveryPublisherProof ?: return null
            val publisher = proofPublisher(proof) ?: return null
            // A non-GitHub publisher still has a proof key so foreign GitHub pages fail.
            return RegistryJsonPublisher(publisher.sourceUrl ?: proof)
        }

        private fun storedRecord(directory: File): Record? {
            val file = directory.resolve("changelog_history.json")
            if (!file.isFile) return null
            val text = runCatching { file.readText() }.getOrNull() ?: return null
            if (text.trimStart().startsWith('[')) return null
            return runCatching { json.decodeFromString<Record>(text) }.getOrNull()
        }

        private fun numericJsonPublisher(directory: File, endpoint: String): RegistryJsonPublisher? {
            if (!RepositoryBundleSettingsStore.read(directory).useSpecificVersion) return null
            if (legacyDiscoveryEndpoint(endpoint)?.bundleId == null) return null
            val metadata = ExternalBundleMetadataStore.read(directory) ?: return null
            if (!metadataProvesLegacyJson(endpoint, metadata)) return null
            val source = metadata.sourceUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return RegistryJsonPublisher(source)
        }

        private fun metadataProvesLegacyJson(endpoint: String, metadata: ExternalBundleMetadata): Boolean {
            val migration = metadata.numericMigration
            if (migration != null) {
                if (endpoint != migration.legacyEndpoint && endpoint != migration.registryEndpoint) return false
                val legacy = legacyDiscoveryEndpoint(migration.legacyEndpoint) ?: return false
                if (metadata.apiHost != ExternalBundlesEndpoints.REGISTRY_HOST) return false
                val target = registryBundleIconSource(migration.registryEndpoint) ?: return false
                val expected = discoveryRegistryMigration(
                    legacy, target.sourceUrl, isPrerelease = metadata.isPrerelease
                ) ?: return false
                if (expected.endpoint != migration.registryEndpoint) return false
                val retainedPath = legacy.repositoryPath != null
                val unresolvedRelease = metadata.bundleId == 0 && legacy.bundleId == null
                if (!retainedPath && !unresolvedRelease && target.prerelease != metadata.isPrerelease) {
                    return false
                }
                return sameDiscoveryRepository(metadata.sourceUrl, target.sourceUrl)
            }
            val legacy = legacyDiscoveryEndpoint(endpoint) ?: return false
            val host = metadata.apiHost?.trim()?.takeIf { it.isNotEmpty() }
            if (host != null && !host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
                !host.equals(legacy.host, true)
            ) return false
            val repository = legacy.sourceUrl
            if (repository != null) {
                if (!sameDiscoveryRepository(metadata.sourceUrl, repository)) return false
            } else {
                val bundleId = legacy.bundleId ?: return false
                if (metadata.bundleId != 0 && metadata.bundleId != bundleId) return false
                if (numericDiscoverySource(metadata.sourceUrl, metadata.ownerName, metadata.repoName) == null) {
                    return false
                }
            }
            if (legacy.prerelease != null && metadata.isPrerelease != legacy.prerelease) return false
            return true
        }

        private val discoveryScope = Regex(
            """([^|]+)\|repo=([^|]+)\|prerelease=(?:null|true|false)(?:\|forge=([^|]+))?""" +
                """(?:\|verifiedPath(?:\|source=([^|]+))?)?"""
        )
        private val githubSource = Regex("""https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9_.-]+)""")

        private fun discoveryPublisher(identity: String?): RegistryJsonPublisher? {
            val scope = identity?.substringAfter("|history|owner=", missingDelimiterValue = "") ?: return null
            val (owner, repo, forge, source) = discoveryScope.matchEntire(scope)?.destructured ?: return null
            // A missing forge suffix means GitHub. Unknown scopes cannot disprove a page.
            if (forge == "unknown" || forge == "invalid") return null
            if (forge.isNotEmpty()) return RegistryJsonPublisher(null)
            // Registry-only names may not form a repository. Use the verified path when present.
            val url = source.ifEmpty { "https://github.com/$owner/$repo" }
            val match = githubSource.matchEntire(url) ?: return null
            if (githubName(match.groupValues[2]) == null) return null
            return RegistryJsonPublisher(url)
        }

        fun discoveryEndpoint(identity: String?): String? =
            identity?.substringBefore("|history|owner=", missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }

        private fun historyEndpoint(identity: String?): String? =
            discoveryEndpoint(identity) ?: historyScope(identity)
                ?.substringBeforeLast("|history|channel=", missingDelimiterValue = "")
                ?.takeIf { it.isNotEmpty() }

        private fun proofPublisher(identity: String?): RegistryJsonPublisher? =
            discoveryPublisher(identity) ?: channelProofPublisher(identity)

        // A pinned JsonPatchBundle at v3 names its channel instead of owner/repo.
        // Require a canonical channel and a registry v3 publisher before accepting it as proof.
        private fun channelProofPublisher(identity: String?): RegistryJsonPublisher? {
            val scope = historyScope(identity) ?: return null
            val endpoint = scope.substringBeforeLast("|history|channel=", missingDelimiterValue = "")
            val channel = scope.substringAfterLast("|history|channel=", missingDelimiterValue = "")
            if (endpoint.isEmpty() || channel.isEmpty()) return null
            val query = registryBundleQuery(endpoint) ?: return null
            if (query.ambiguous) return null
            val selector = query["channel"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val endpointChannel = when (selector) {
                null -> null
                "stable", "release" -> "RELEASE"
                "prerelease", "dev" -> "PRERELEASE"
                "any", "latest" -> "LATEST"
                else -> return null
            }
            if (endpointChannel != null && endpointChannel != channel) return null
            val source = registryBundleIconSource(endpoint)?.sourceUrl ?: return null
            if (!sameDiscoveryRepository(source, source)) return null
            return RegistryJsonPublisher(source)
        }

        // Only unscoped numeric GitHub history can have legacy case or clone aliases.
        // Keep the endpoint spelling (including catalog and ID) and channel exact.
        private val numericHistory = Regex(
            """(https?://[^/?#|@]+/(?:api/v[12]/bundle/[0-9]+/?|bundles/id/?\?id=[0-9]+))""" +
                """\|history\|owner=([A-Za-z0-9-]+)\|repo=([A-Za-z0-9_.-]+)\|prerelease=(null|true|false)"""
        )

        private fun githubName(repo: String): String? {
            val name = repo.removeSuffix(".git")
            if (name.isEmpty() || name == "." || name == ".." || name.endsWith(".git", ignoreCase = true)) return null
            return name
        }

        private fun numericKey(identity: String?): String? {
            val match = numericHistory.matchEntire(identity ?: return null) ?: return null
            val (endpoint, owner, repo, channel) = match.destructured
            val id = endpoint.trimEnd('/').substringAfterLast('/').substringAfter("?id=")
            if ((id.toIntOrNull() ?: 0) <= 0) return null
            val name = githubName(repo) ?: return null
            return "$endpoint|${owner.lowercase()}/${name.lowercase()}|$channel"
        }

        private fun matchesIdentity(stored: String?, current: String?): Boolean {
            if (stored == current) return true
            val key = numericKey(current) ?: return false
            return key == numericKey(stored)
        }

        private val scopedIdentity = Regex("""(.+\|history\|channel=(?:RELEASE|PRERELEASE|LATEST))(?:\|credential=[A-Za-z0-9-]+)?""")
        private fun historyScope(identity: String?) = identity?.let { scopedIdentity.matchEntire(it)?.groupValues?.get(1) }
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
