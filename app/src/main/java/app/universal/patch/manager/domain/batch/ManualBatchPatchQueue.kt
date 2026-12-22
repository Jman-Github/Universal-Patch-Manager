package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.PendingPatchOptionInputOwnership
import app.universal.patch.manager.domain.repository.PatchOptionInputManager
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PatchSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

data class ManualBatchPatchEntry(
    val input: SelectedApp,
    val selection: PatchSelection,
    val options: Options,
    val useMount: Boolean,
    val signatureWorkflow: PatchProfilePayload.SignatureWorkflow? = null,
    val sourceEntryKey: String? = null,
    // Identifies the entry: the same app can be queued once for each set of patch bundles.
    val key: String = input.packageName,
    val pendingMorpheOptions: PatchProfilePayload? = null,
    // A newly queued row is an explicit submission, even on its first resolution.
    val preserveOnAttach: Boolean = true,
    val restoredRequest: PatchProfilePayload? = null,
    val downloadScope: DownloadPatchScope? = null,
)

/**
 * The entry an upsert replaces: the one with [key] when given, otherwise the same app patched
 * with the same bundles. Queueing the app with other bundles adds a separate entry.
 */
internal fun manualBatchEntryIndex(
    entries: List<ManualBatchPatchEntry>,
    key: String?,
    packageName: String,
    selection: PatchSelection
): Int = if (key != null) {
    entries.indexOfFirst { it.key == key }
} else {
    entries.indexOfFirst {
        it.input.packageName == packageName && it.selection.keys == selection.keys
    }
}

/** The package name for an app's first entry, then a numbered key for each further entry. */
internal fun nextManualBatchEntryKey(
    entries: List<ManualBatchPatchEntry>,
    packageName: String
): String {
    val used = entries.mapTo(mutableSetOf()) { it.key }
    if (packageName !in used) return packageName
    return generateSequence(2) { it + 1 }
        .map { "$packageName#$it" }
        .first { it !in used }
}

class ManualBatchPatchQueue internal constructor(
    private val inputDirectory: () -> File,
    private val inputPaths: (Any?) -> Set<String>,
    private val optionOwnership: PendingPatchOptionInputOwnership,
) {
    constructor(filesystem: Filesystem, inputs: PatchOptionInputManager) : this(
        { filesystem.uiTempDir }, inputs::pendingInputsIn, inputs.pendingInputOwnership()
    )

    private val lock = Any()
    private val mutableEntries = MutableStateFlow<List<ManualBatchPatchEntry>>(emptyList())
    val entries = mutableEntries.asStateFlow()
    private val ownedSourcePaths = mutableSetOf<String>()
    private val retainedSourcePaths = mutableMapOf<Any, MutableSet<String>>()
    private val retainedOptionPaths = mutableMapOf<Any, MutableSet<String>>()
    private var queueGeneration = 0L
    // Submissions invalidate a retained review. Its own edits, reorder and checked attachments do not.
    private var reviewRevision = 0L

    internal fun reviewSnapshot() = synchronized(lock) { reviewRevision to mutableEntries.value.toList() }

    internal fun <T> withCurrentReview(revision: Long?, action: (List<ManualBatchPatchEntry>) -> T): T? =
        synchronized(lock) { if (revision == reviewRevision) action(mutableEntries.value) else null }

    /** An attachment must replace the exact entry selected before inspection, never a reused key. */
    suspend fun upsert(
        input: SelectedApp,
        selection: PatchSelection,
        options: Options,
        useMount: Boolean,
        signatureWorkflow: PatchProfilePayload.SignatureWorkflow? = null,
        sourceEntryKey: String? = null,
        key: String? = null,
        pendingMorpheOptions: PatchProfilePayload? = null,
        preserveOnAttach: Boolean = true,
        downloadScope: DownloadPatchScope? = null,
        expectedEntry: ManualBatchPatchEntry? = null,
    ): Boolean {
        val generationAtStart = synchronized(lock) { queueGeneration }
        return withContext(Dispatchers.IO) {
            // A dispatcher switch can discard a successfully copied result on cancellation.
            // Stage and transfer ownership in one context; until publication we own cleanup.
            val context = coroutineContext
            val (preparedInput, ownedPath) = prepareManualBatchInput(input, inputDirectory(), context::ensureActive)
            var published = false
            try {
                synchronized(lock) {
                    context.ensureActive()
                    if (generationAtStart != queueGeneration) return@synchronized false
                    val current = mutableEntries.value
                    val queuedSelection = selection.filterValues { it.isNotEmpty() }
                    val index = manualBatchEntryIndex(
                        current,
                        key,
                        preparedInput.packageName,
                        queuedSelection
                    )
                    val previous = current.getOrNull(index)
                    if (expectedEntry != null && previous !== expectedEntry) return@synchronized false
                    val replacement = ManualBatchPatchEntry(
                        input = preparedInput,
                        selection = queuedSelection,
                        options = options,
                        downloadScope = downloadScope,
                        pendingMorpheOptions = pendingMorpheOptions,
                        preserveOnAttach = preserveOnAttach,
                        useMount = useMount,
                        signatureWorkflow = signatureWorkflow,
                        sourceEntryKey = sourceEntryKey,
                        key = previous?.key
                            ?: key
                            ?: nextManualBatchEntryKey(current, preparedInput.packageName),
                    )
                    if (expectedEntry == null) reviewRevision++
                    mutableEntries.value = if (previous == null) {
                        current + replacement
                    } else {
                        current.toMutableList().also { it[index] = replacement }
                    }
                    ownedPath?.let(ownedSourcePaths::add)
                    published = true
                    deleteOwnedInput(previous?.input)
                    reconcileOptions()
                    true
                }
            } finally {
                if (!published) ownedPath?.let { File(it).delete() }
            }
        }
    }

    fun updateConfiguration(
        key: String,
        selection: PatchSelection,
        options: Options,
        preserveOnAttach: Boolean,
        pendingMorpheOptions: PatchProfilePayload?,
        downloadScope: DownloadPatchScope? = null,
    ) {
        synchronized(lock) {
            mutableEntries.value = mutableEntries.value.map { entry ->
                if (entry.key == key) {
                    entry.copy(
                        selection = selection.filterValues { it.isNotEmpty() },
                        downloadScope = downloadScope,
                        options = options,
                        preserveOnAttach = preserveOnAttach,
                        pendingMorpheOptions = pendingMorpheOptions,
                    )
                } else {
                    entry
                }
            }
            reconcileOptions()
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            val previous = mutableEntries.value.firstOrNull { it.key == key }
            if (previous != null) reviewRevision++
            mutableEntries.value = mutableEntries.value.filterNot { it.key == key }
            deleteOwnedInput(previous?.input)
            reconcileOptions()
        }
    }

    fun clear() {
        synchronized(lock) {
            queueGeneration++
            reviewRevision++
            mutableEntries.value = emptyList()
            ownedSourcePaths.toList().forEach(::deleteIfUnused)
            reconcileOptions()
        }
    }

    fun snapshot(): List<ManualBatchPatchEntry> = synchronized(lock) {
        mutableEntries.value.toList()
    }

    fun reorder(keys: List<String>) {
        synchronized(lock) {
            val order = keys.distinct().withIndex().associate { it.value to it.index }
            mutableEntries.value = mutableEntries.value.withIndex()
                .sortedWith(
                    compareBy<IndexedValue<ManualBatchPatchEntry>> {
                        order[it.value.key] ?: Int.MAX_VALUE
                    }.thenBy { it.index }
                )
                .map { it.value }
        }
    }

    private fun queuedOptionPaths() = mutableEntries.value.flatMapTo(mutableSetOf()) { entry ->
        inputPaths(listOf(entry.options, entry.pendingMorpheOptions))
    }

    private fun reconcileOptions() {
        val referenced = queuedOptionPaths()
        retainedOptionPaths.values.forEach { referenced.addAll(it) }
        optionOwnership.reconcile(referenced)
    }

    // The selector can replace rows while a later worker still needs their APKs and option files.
    internal fun retainReviewInputs(owner: Any) = synchronized(lock) {
        retainedOptionPaths.getOrPut(owner) { mutableSetOf() }.addAll(queuedOptionPaths())
        val retained = retainedSourcePaths.getOrPut(owner) { mutableSetOf() }
        mutableEntries.value.forEach { entry ->
            pathOf(entry.input)?.takeIf { it in ownedSourcePaths }?.let(retained::add)
        }
    }

    internal fun releaseReviewInputs(owner: Any) {
        synchronized(lock) {
            retainedSourcePaths.remove(owner)?.forEach(::deleteIfUnused)
            if (retainedOptionPaths.remove(owner) != null) reconcileOptions()
        }
    }

    private fun pathOf(app: SelectedApp?) = (app as? SelectedApp.Local)?.file?.let { file ->
        runCatching(file::getCanonicalPath).getOrElse { file.absolutePath }
    }

    private fun deleteOwnedInput(input: SelectedApp?) {
        pathOf(input)?.let(::deleteIfUnused)
    }

    private fun deleteIfUnused(path: String) {
        if (path !in ownedSourcePaths || retainedSourcePaths.values.any { path in it } ||
            mutableEntries.value.any { pathOf(it.input) == path }) return
        val file = File(path)
        if (file.delete() || !file.exists()) ownedSourcePaths.remove(path)
    }
}


internal fun prepareManualBatchInput(
    input: SelectedApp,
    targetDirectory: File,
    checkActive: () -> Unit = {}
): Pair<SelectedApp, String?> {
    if (input !is SelectedApp.Local || !input.temporary) return input to null
    // A disappearing picker file is a failed submission, not a replacement for a valid queued copy.
    if (!input.file.isFile) throw java.io.FileNotFoundException(input.file.path)
    val extension = input.file.extension.ifBlank { "apk" }
    val safePackage = input.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
    checkActive()
    targetDirectory.mkdirs()
    val target = File.createTempFile("manual_batch_${safePackage}_", ".$extension", targetDirectory)
    var copied = false
    try {
        input.file.inputStream().use { source -> target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val read = source.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
        } }
        check(target.isFile && target.length() == input.file.length()) {
            "Failed to verify the manual batch APK copy"
        }
        copied = true
    } finally {
        if (!copied) target.delete()
    }
    val ownedPath = runCatching(target::getCanonicalPath).getOrElse { target.absolutePath }
    return input.copy(file = target, temporary = false) to ownedPath
}
