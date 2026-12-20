package app.universal.patch.manager.domain.repository

import android.app.Application
import android.text.Html
import app.universal.patch.manager.util.managerStorageContext
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.plugins.timeout
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** Registry metadata with store lookups as a fallback for non-discovery screens. */
class AppNameRepository internal constructor(
    private val directory: File,
    private val http: HttpClient,
    private val json: Json,
    private val clock: () -> Long,
    private val decode: (String) -> String
) {
    constructor(app: Application, http: HttpClient, json: Json) : this(
        File(app.managerStorageContext.cacheDir, "app-names"), http, json, System::currentTimeMillis,
        { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString() }
    )

    private val locks = AppMetadataRequestLocks()
    private val diskMutex = Mutex()
    private var diskPruned = false
    // Store outages must not hold up API metadata for the rest of the list.
    private val registryRequests = Semaphore(6)
    private val storeRequests = Semaphore(2)
    private val memory = LinkedHashMap<String, CachedAppName>(16, 0.75f, true)
    // Share pending URLs between visible rows, but publish them only after Coil decodes the image.
    private val alternatives = LinkedHashMap<String, Pair<String, CachedAppName>>()
    private val providerRetryAt = ConcurrentHashMap<String, Long>()
    private val mutableNames = MutableStateFlow<Map<String, String>>(emptyMap())
    private val publishedNames = mutableNames.asStateFlow()
    private val mutableIcons = MutableStateFlow<Map<String, String>>(emptyMap())
    private val publishedIcons = mutableIcons.asStateFlow()
    private var nextPreviewExpiry = Long.MAX_VALUE

    // Compose reads the initial values before its lookup coroutine starts.
    val names get() = publishedNames.also { expirePreviews() }
    val icons get() = publishedIcons.also { expirePreviews() }

    private fun expirePreviews() = synchronized(memory) {
        val now = clock()
        if (now < nextPreviewExpiry) return@synchronized
        nextPreviewExpiry = Long.MAX_VALUE
        val expired = mutableSetOf<String>()
        for ((pkg, entry) in memory) {
            if (!entry.previewOnly) continue
            if (!entry.isFresh(now)) expired.add(pkg)
            else nextPreviewExpiry = minOf(nextPreviewExpiry, entry.checkedAt + entry.ttlMs)
        }
        if (expired.isNotEmpty()) {
            expired.forEach { restoreDetail(it, now) }
            publishEntries()
        }
    }

    suspend fun resolve(packageName: String, localLabel: String? = null): String {
        localLabel?.trim()?.takeIf { it.isNotBlank() && it != packageName }?.let { return it }
        return lookup(packageName, labelOnly = true)?.name ?: packageName
    }

    internal suspend fun resolveRetainedLabel(packageName: String, localLabel: String?): String {
        localLabel?.trim()?.takeIf { it.isNotBlank() && it != packageName }?.let { return it }
        return lookup(packageName, labelOnly = true)?.retainedName() ?: packageName
    }

    private fun CachedAppName.retainedName() = if (previewOnly) detail?.takeIf { it.isFresh(clock()) }?.name else name

    suspend fun resolveIconUrl(packageName: String): String? = lookup(packageName)?.iconUrl

    // Only the live flow may display a preview. A row can retain a durable icon across LRU eviction.
    internal suspend fun resolveRetainedIcon(packageName: String): String? =
        lookup(packageName)?.takeUnless { it.previewOnly }?.iconUrl

    internal suspend fun recoverIcon(packageName: String, failedUrl: String): String? =
        lookup(packageName, failedUrl = failedUrl)?.takeUnless { it.previewOnly }?.iconUrl

    // The list receives preview names through the live flow. If a preview disappears before
    // the row is composed, resume the ordinary lookup without holding a prefetch permit.
    internal suspend fun selectorLabel(packageName: String): String {
        while (true) {
            val entry = prefetchEntry(packageName) ?: return packageName
            entry.retainedName()?.let { return it }
            if (!entry.previewOnly) return packageName
            withTimeoutOrNull(entry.checkedAt + entry.ttlMs - clock()) {
                publishedNames.first { it[packageName] != entry.name }
            }
        }
    }

    internal suspend fun prefetchLabel(packageName: String): String =
        prefetchEntry(packageName)?.retainedName() ?: packageName

    private suspend fun prefetchEntry(packageName: String): CachedAppName? {
        // Warm disk hits should not wait for unrelated network requests.
        return lookup(packageName, cacheOnly = true, labelOnly = true)
            ?: locks.withPrefetchPermit { lookup(packageName, labelOnly = true) }
    }

    internal suspend fun rememberCatalogApp(packageName: String, label: String?, url: String?) {
        if (!appNamePackagePattern.matches(packageName)) return
        val name = label?.trim()?.takeIf { it.length in 1..200 && it != packageName }
        val icon = safeRegistryAppIconUrl(url)
        if (name == null || icon == null) {
            locks.withLock(packageName) { removePreview(packageName) }
            return
        }
        // Discovery may be showing a saved preview. Prefer fresh entries and never write a preview to disk.
        lookup(packageName, cacheOnly = true, preview = CachedAppName(name, clock(),
            10L * 60 * 1000, icon, metadataVersion = 3, previewOnly = true))
    }

    private fun removePreview(packageName: String) = synchronized(memory) {
        if (memory[packageName]?.previewOnly == true) {
            restoreDetail(packageName, clock())
            publishEntries()
        }
    }

    // Called under the memory lock. A preview may supply just the missing image.
    private fun restoreDetail(packageName: String, now: Long) {
        alternatives.remove(packageName)
        memory.remove(packageName)?.detail?.takeIf { it.isFresh(now) }?.let { memory[packageName] = it }
    }

    private suspend fun lookup(
        packageName: String,
        cacheOnly: Boolean = false,
        labelOnly: Boolean = false,
        preview: CachedAppName? = null,
        failedUrl: String? = null
    ): CachedAppName? {
        expirePreviews()
        fun usable(entry: CachedAppName) = entry.isFresh(clock()) &&
            (preview == null || (!entry.previewOnly && entry.iconUrl != null)) &&
            (failedUrl == null || (entry.iconUrl != null && entry.iconUrl != failedUrl))
        synchronized(memory) { memory[packageName]?.takeIf(::usable) }?.let { return it }
        return withContext(Dispatchers.IO) {
            if (!appNamePackagePattern.matches(packageName)) return@withContext null
            locks.withLock(packageName) {
                val file = File(directory, "$packageName.json")
                expirePreviews()
                val current = synchronized(memory) { memory[packageName] }
                if (current != null && usable(current)) return@withLock current
                // A selector waiting for a preview can wake before Coil confirms the replacement.
                // Reuse the lookup's label without publishing or discarding its pending image.
                if (labelOnly) {
                    val pending = synchronized(memory) { alternatives[packageName]?.second }
                    if (pending != null && pending.isFresh(clock())) return@withLock pending
                }
                if (failedUrl != null) {
                    if (current?.previewOnly == true && current.iconUrl == failedUrl) removePreview(packageName)
                    val pending = synchronized(memory) { alternatives[packageName] }
                    if (pending?.first == failedUrl && pending.second.isFresh(clock())) return@withLock pending.second
                }
                // Never use a Discovery preview as the fallback for a durable write.
                // During recovery the live label may have no confirmed image yet. Restore the
                // previous icon only on a later lookup, so it cannot mask the pending alternative.
                val cached = current?.detail ?: current?.takeUnless { it.previewOnly } ?: diskMutex.withLock {
                    if (!diskPruned) {
                        pruneDisk()
                        diskPruned = true
                    }
                    runCatching {
                        require(file.length() in 1..MAX_METADATA_FILE_BYTES)
                        json.decodeFromString<CachedAppName>(file.readText()).also {
                            file.setLastModified(clock())
                        }
                    }.getOrNull()
                }
                // A pending image takes precedence over a recent miss until Coil confirms it.
                val recentMiss = failedUrl != null && cached?.iconUrl == null && cached?.isFresh(clock()) == true
                if (cached != null && (usable(cached) || recentMiss)) {
                    rememberEntry(packageName, cached)
                    return@withLock cached
                }
                // Show the durable icon immediately while refreshing, but never re-publish a failed URL.
                if (cached != null && preview == null && failedUrl == null) rememberEntry(packageName, cached)
                if (cacheOnly) {
                    val display = preview?.let {
                        val detail = cached?.takeIf { entry -> entry.isFresh(clock()) }
                        it.copy(name = detail?.name ?: it.name, detail = detail)
                    }
                    display?.let { rememberEntry(packageName, it) }
                    return@withLock display
                }
                run {
                    val fallbackIcon = cached?.iconUrl?.takeUnless { it == failedUrl }
                    var failed = failedUrl != null
                    val freshDetail = cached?.takeIf { failedUrl != null && it.isFresh(clock()) }
                    var name = freshDetail?.name
                    var iconUrl: String? = null
                    var retryUrl = freshDetail?.iconUrl
                    val pages = listOf(
                        "registry" to "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/apps/$packageName",
                        "fdroid" to "https://f-droid.org/en/packages/$packageName/",
                        "izzy" to "https://apt.izzysoft.de/fdroid/index/apk/$packageName",
                        "play" to "https://play.google.com/store/apps/details?id=$packageName&hl=en&gl=US",
                        "play" to "https://play.google.com/store/apps/details?id=$packageName&hl=en&gl=GB",
                        "play" to "https://play.google.com/store/apps/details?id=$packageName&hl=en&gl=IN"
                    )
                    for ((provider, url) in pages) {
                        if (provider == "registry" && failedUrl != null && freshDetail?.iconUrl == failedUrl) continue
                        if (clock() < (providerRetryAt[provider] ?: 0L)) {
                            failed = true
                            continue
                        }
                        try {
                            val metadata = (if (provider == "registry") registryRequests else storeRequests).withPermit {
                                expirePreviews()
                                // A queued lookup may have been rate-limited by an earlier request.
                                if (clock() < (providerRetryAt[provider] ?: 0L)) {
                                    failed = true
                                    return@withPermit null
                                }
                                http.prepareGet(url) {
                                    timeout { requestTimeoutMillis = 6_000; socketTimeoutMillis = 6_000 }
                                }.execute { response ->
                                    if (response.status.value == 404) return@execute null
                                    if (response.status.value == 429 || response.status.value == 503) {
                                        val seconds = response.headers["Retry-After"]?.toLongOrNull()
                                            ?.coerceIn(60, 86_400) ?: 600L
                                        providerRetryAt.merge(provider, clock() + seconds * 1000, ::maxOf)
                                    }
                                    if (response.status.value != 200) { failed = true; return@execute null }
                                    // Stream rather than buffering an unbounded listing in HttpClient.get.
                                    val bytes = response.bodyAsChannel().readRemaining(2_000_001).readByteArray()
                                    if (bytes.size > 2_000_000) { failed = true; return@execute null }
                                    val html = bytes.toString(Charsets.UTF_8)
                                    if (provider == "registry") {
                                        return@execute parseRegistryAppMetadata(html, packageName)
                                    }
                                    val parsedName = parseStoreAppName(html, provider, packageName)?.let {
                                        decode(it).trim()
                                    }?.takeIf { it.isNotBlank() && it.length <= 200 && it != packageName }
                                    // A successful HTTP response without usable metadata may be a
                                    // consent/error page, not evidence that this app is unlisted.
                                    if (parsedName == null) failed = true
                                    parsedName to parseStoreAppIconUrl(html, provider, packageName)
                                }
                            }
                            // A provider repeating the failed URL is not evidence it beats another saved icon.
                            if (failedUrl != null && fallbackIcon == null && metadata?.second == failedUrl) {
                                retryUrl = failedUrl
                            }
                            if (failedUrl != null && name == null && metadata?.first != null) {
                                // A missing image must not hold back a valid detail label.
                                rememberEntry(packageName, CachedAppName(metadata.first, 0, 0,
                                    freshDetail?.iconUrl, metadataVersion = 3,
                                    detail = cached?.copy(name = metadata.first)))
                            }
                            if (name == null) name = metadata?.first
                            if (iconUrl == null) iconUrl = metadata?.second?.takeUnless { it == failedUrl }
                            if (failedUrl == null && (name == null || iconUrl == null) &&
                                (metadata?.first != null || metadata?.second != null)) {
                                // Show partial API results immediately while missing fields use fallback.
                                rememberEntry(packageName, CachedAppName(name ?: cached?.name, 0, 0,
                                    iconUrl ?: fallbackIcon, metadataVersion = 3))
                            }
                            if (name != null && iconUrl != null) break
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) {
                            failed = true
                            // Do not repeat a failing/offline provider for every app in the picker.
                            providerRetryAt.merge(provider, clock() + 60_000, ::maxOf)
                        }
                    }
                    // Queueing and network time must not consume the result's cache lifetime.
                    val entry = CachedAppName(name ?: cached?.name, clock(), when {
                        failed -> 10L * 60 * 1000
                        // Recheck the primary API daily even when stores supplied a fallback.
                        else -> 24L * 60 * 60 * 1000
                    }, if (failedUrl == null) iconUrl ?: fallbackIcon else iconUrl, metadataVersion = 3)
                    if (failedUrl == null) {
                        saveEntry(packageName, entry)
                    } else {
                        // Retain direct metadata separately. A failed store search is shared for the
                        // same short interval as a pending alternative, without blocking image retries.
                        if (retryUrl == null && iconUrl != null) {
                            // No original to retry. Keep the label visible but do not cache a miss:
                            // if the row leaves before confirmation, the next lookup must try again.
                            rememberEntry(packageName, entry.copy(iconUrl = null, ttlMs = 0,
                                detail = cached?.copy(name = entry.name)))
                        } else if (cached == null || !cached.isFresh(clock()) || (cached.name == null && name != null)) {
                            saveEntry(packageName, entry.copy(iconUrl = retryUrl ?: cached?.iconUrl))
                        }
                        synchronized(memory) {
                            alternatives[packageName] = failedUrl to entry
                            while (alternatives.size > MAX_MEMORY_ENTRIES) alternatives.remove(alternatives.keys.first())
                        }
                    }
                    entry
                }
            }
        }
    }

    internal suspend fun confirmIcon(packageName: String, failedUrl: String, loadedUrl: String) {
        withContext(Dispatchers.IO) {
            locks.withLock(packageName) {
                val pending = synchronized(memory) { alternatives[packageName] } ?: return@withLock
                if (pending.first == failedUrl && pending.second.iconUrl == loadedUrl && pending.second.isFresh(clock())) {
                    saveEntry(packageName, pending.second)
                }
            }
        }
    }

    private suspend fun saveEntry(packageName: String, entry: CachedAppName) {
        rememberEntry(packageName, entry)
        val file = File(directory, "$packageName.json")
        diskMutex.withLock {
            runCatching {
                directory.mkdirs()
                val temporary = File(directory, "$packageName.tmp")
                try {
                    temporary.writeText(json.encodeToString(entry))
                    Files.move(temporary.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    temporary.delete()
                }
            }
            pruneDisk()
        }
    }

    private fun rememberEntry(packageName: String, entry: CachedAppName) = synchronized(memory) {
        alternatives.remove(packageName)
        if (entry.previewOnly) {
            if (!entry.isFresh(clock())) return@synchronized
            nextPreviewExpiry = minOf(nextPreviewExpiry, entry.checkedAt + entry.ttlMs)
        }
        memory[packageName] = entry
        while (memory.size > MAX_MEMORY_ENTRIES) memory.remove(memory.keys.first())
        publishEntries()
    }

    private fun publishEntries() {
        // Published metadata is bounded too, not just the backing cache.
        mutableNames.update { memory.mapNotNull { (pkg, value) -> value.name?.let { pkg to it } }.toMap() }
        mutableIcons.update { memory.mapNotNull { (pkg, value) -> value.iconUrl?.let { pkg to it } }.toMap() }
    }

    /** Only direct files in this dedicated metadata directory are ever removed. */
    private fun pruneDisk() {
        runCatching { pruneAppMetadataCache(directory, clock()) }
    }

    private companion object {
        const val MAX_MEMORY_ENTRIES = 512
    }
}

@Serializable
private data class CachedAppName(
    val name: String?, val checkedAt: Long, val ttlMs: Long,
    val iconUrl: String? = null, val metadataVersion: Int = 0,
    @kotlinx.serialization.Transient val previewOnly: Boolean = false,
    @kotlinx.serialization.Transient val detail: CachedAppName? = null
)

private fun CachedAppName.isFresh(now: Long): Boolean =
    (metadataVersion >= 3 || (metadataVersion == 2 && iconUrl != null)) && now - checkedAt in 0 until ttlMs
