package app.universal.patch.manager.worker

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.manager.KeystoreManager
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.repository.AppEntryArchive
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatchOptionsRepository
import app.universal.patch.manager.domain.repository.PatchProfileRepository
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.ui.viewmodel.ManagerSettingsExportFile
import app.universal.patch.manager.ui.viewmodel.PatchProfileExportFile
import app.universal.patch.manager.ui.viewmodel.everythingBackup
import app.universal.patch.manager.ui.viewmodel.managerSettingsBackup
import app.universal.patch.manager.ui.viewmodel.patchBundlesBackup
import app.universal.patch.manager.util.managerStorageContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the Import & Export screen can back up on a schedule, in the order it lists them. */
enum class AutoBackupItem(
    @StringRes val title: Int,
    @StringRes val description: Int,
    internal val key: String,
    internal val extension: String = "json"
) {
    KEYSTORE(R.string.auto_backup_keystore, R.string.auto_backup_keystore_description, "keystore"),
    EVERYTHING(R.string.auto_backup_everything, R.string.auto_backup_everything_description, "everything"),
    PATCH_BUNDLES(R.string.auto_backup_patch_bundles, R.string.auto_backup_patch_bundles_description, "bundles"),
    PATCH_PROFILES(R.string.auto_backup_patch_profiles, R.string.auto_backup_patch_profiles_description, "profiles"),
    MANAGER_SETTINGS(R.string.auto_backup_manager_settings, R.string.auto_backup_manager_settings_description, "settings"),
    APP_ENTRIES(R.string.auto_backup_app_entries, R.string.auto_backup_app_entries_description, "app-entries", "zip")
}

enum class AutoBackupFrequency(@StringRes val displayName: Int, internal val days: Long) {
    NEVER(R.string.never, 0),
    DAILY(R.string.daily, 1),
    WEEKLY(R.string.weekly, 7),
    MONTHLY(R.string.monthly, 30)
}

/** When a backup is due and which copies it keeps, apart from Android so it can be tested on its own. */
internal object AutoBackupPolicy {
    /** Copies of each kind kept in the folder. Keystores are kept whatever their number. */
    const val KEEP_COPIES = 7

    private const val DAY_MS = 24L * 60 * 60 * 1000

    // The daily run drifts by up to the flex WorkManager allows, so a period counts as over a little early
    private const val EARLY_MS = 2L * 60 * 60 * 1000

    fun isDue(frequency: AutoBackupFrequency, lastBackupAt: Long, now: Long): Boolean = when {
        frequency == AutoBackupFrequency.NEVER -> false
        // Never backed up, or the clock was set back past the last backup
        lastBackupAt <= 0L || now < lastBackupAt -> true
        else -> now - lastBackupAt >= frequency.days * DAY_MS - EARLY_MS
    }

    private fun copyPattern(item: AutoBackupItem) =
        Regex("""upm-${item.key}-[0-9]{13}-[0-9a-f]{64}\.${item.extension}""")

    fun copyName(item: AutoBackupItem, timestamp: Long, digest: String) =
        "upm-${item.key}-$timestamp-$digest.${item.extension}"

    fun keystoreName(digest: String) = "upm-keystore-$digest.keystore"

    /** The copies of [item] among [names], newest first. */
    fun copiesOf(item: AutoBackupItem, names: Iterable<String>): List<String> =
        names.filter(copyPattern(item)::matches).sortedDescending()

    /** Whether the newest copy among [copies], newest first, already holds content with [digest]. */
    fun isUnchanged(copies: List<String>, digest: String): Boolean =
        copies.firstOrNull()?.substringBeforeLast('.')?.endsWith("-$digest") == true

    /** Of [copies], newest first before a new one is written, those to delete once it is. */
    fun toPrune(copies: List<String>): List<String> = copies.drop(KEEP_COPIES - 1)

    /** [frequencies] as settings exports carry them, keyed by kind so renaming an entry breaks no backup. */
    fun encodeFrequencies(frequencies: Map<AutoBackupItem, AutoBackupFrequency>): Map<String, String> =
        frequencies.entries.associate { (item, frequency) -> item.key to frequency.name }

    /** What an import does with the folder a settings export named. */
    enum class FolderRestore {
        /** Back up there from now on. */
        USE,

        /** Keep it only as where the picker opens, to choose it again. */
        SUGGEST,

        /** Leave it: the folder chosen here works and the imported one does not. */
        IGNORE
    }

    /**
     * An imported folder this install can write to replaces the current one, as any imported
     * setting does. One it cannot, such as a tree chosen on another install, never replaces a
     * folder that works; otherwise it is offered as where to choose again.
     */
    fun restoreFolder(importedUsable: Boolean, currentWorks: Boolean): FolderRestore = when {
        importedUsable -> FolderRestore.USE
        currentWorks -> FolderRestore.IGNORE
        else -> FolderRestore.SUGGEST
    }

    /** The frequencies in [exported], leaving out kinds and frequencies this version does not know. */
    fun decodeFrequencies(exported: Map<String, String>): Map<AutoBackupItem, AutoBackupFrequency> =
        exported.mapNotNull { (key, name) ->
            val item = AutoBackupItem.entries.firstOrNull { it.key == key } ?: return@mapNotNull null
            val frequency = AutoBackupFrequency.entries.firstOrNull { it.name == name } ?: return@mapNotNull null
            item to frequency
        }.toMap()
}

/**
 * The folder backups go to: one chosen in the system picker, reached through its document provider,
 * or a path chosen in the custom file picker, written to directly.
 */
internal interface BackupFolder {
    fun names(): List<String>

    /** The size of the file [name], or null if there is none. */
    fun length(name: String): Long?

    /** Writes [name], leaving nothing behind if [writeContents] fails. */
    fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit)

    fun delete(name: String)
}

private class DocumentBackupFolder(private val context: Context, private val directory: DocumentFile) : BackupFolder {
    override fun names() = directory.listFiles().mapNotNull { it.name }

    override fun length(name: String) = directory.findFile(name)?.length()

    override fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit) {
        val output = directory.createFile(mime, name) ?: throw IOException("Could not create $name")
        try {
            val stream = context.contentResolver.openOutputStream(output.uri, "wt") ?: throw IOException("Could not open $name")
            stream.buffered().use(writeContents)
        } catch (error: Exception) {
            output.delete()
            throw error
        }
    }

    override fun delete(name: String) {
        directory.findFile(name)?.delete()
    }
}

internal class PathBackupFolder(private val directory: File) : BackupFolder {
    override fun names() = directory.list()?.toList().orEmpty()

    override fun length(name: String) = directory.resolve(name).takeIf(File::isFile)?.length()

    override fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit) {
        // Written aside first, so a copy cut short never passes for a finished one
        val partial = directory.resolve("$name.partial")
        try {
            partial.outputStream().buffered().use(writeContents)
            if (!partial.renameTo(directory.resolve(name))) throw IOException("Could not save $name")
        } finally {
            partial.delete()
        }
    }

    override fun delete(name: String) {
        directory.resolve(name).delete()
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Writes [json] as a new copy of [item] made at [now], unless the newest already holds it, and keeps the newest few. */
internal fun BackupFolder.writeCopy(item: AutoBackupItem, json: String, now: Long) {
    val bytes = json.toByteArray()
    val digest = sha256Hex(bytes)
    val copies = AutoBackupPolicy.copiesOf(item, names())
    if (AutoBackupPolicy.isUnchanged(copies, digest)) return
    write(AutoBackupPolicy.copyName(item, now, digest), "application/json") { it.write(bytes) }
    AutoBackupPolicy.toPrune(copies).forEach(::delete)
}

/** Keeps the same history as JSON backups while streaming the potentially large ZIP. */
internal suspend fun BackupFolder.writeAppEntriesCopy(archive: File, now: Long) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(128 * 1024)
    fun readChunks(consume: (Int) -> Unit) {
        archive.inputStream().use { input ->
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                consume(count)
            }
        }
    }

    val checksum = MessageDigest.getInstance("SHA-256")
    readChunks { count -> checksum.update(buffer, 0, count) }
    val digest = checksum.digest().joinToString("") { "%02x".format(it) }
    val item = AutoBackupItem.APP_ENTRIES
    val copies = AutoBackupPolicy.copiesOf(item, names())
    val incomplete = copies.firstOrNull()?.takeIf { AutoBackupPolicy.isUnchanged(copies, digest) }
    if (incomplete != null && length(incomplete) == archive.length()) return

    var timestamp = now
    var name = AutoBackupPolicy.copyName(item, timestamp, digest)
    // A retry can have the same clock timestamp as an incomplete copy.
    while (name in copies) {
        name = AutoBackupPolicy.copyName(item, ++timestamp, digest)
    }
    write(name, "application/zip") { output ->
        readChunks { count -> output.write(buffer, 0, count) }
        context.ensureActive()
    }
    incomplete?.let(::delete)
    AutoBackupPolicy.toPrune(copies.filterNot { it == incomplete }).forEach(::delete)
}

/** Writes [key] unless a whole copy of it is already there. Keystores are never pruned, so an old key is never lost. */
internal fun BackupFolder.writeKeystore(key: ByteArray) {
    val name = AutoBackupPolicy.keystoreName(sha256Hex(key))
    val existing = length(name)
    if (existing == key.size.toLong()) return
    if (existing != null) delete(name)
    write(name, "application/octet-stream") { it.write(key) }
}

/**
 * Backs up the keystore, everything, patch bundles, patch profiles, manager settings and app entries to a folder
 * the user chose, each as often as they set it. It runs once a day and backs up whatever is due.
 *
 * Copies are written only when their content changed. Scheduled settings leave out the GitHub token
 * and the keystore passwords, since the folder may sync elsewhere.
 */
class AutoBackupWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params), KoinComponent {

    override suspend fun doWork(): Result = runLock.withLock {
        withContext(Dispatchers.IO) { backUpDue() }
    }

    private suspend fun backUpDue(): Result {
        val context = applicationContext
        val target = folder(context) ?: return Result.success()
        val now = System.currentTimeMillis()
        val due = AutoBackupItem.entries.filter { item ->
            AutoBackupPolicy.isDue(frequency(context, item), lastCheck(context, item), now)
        }
        if (due.isEmpty()) return Result.success()

        val directory = openFolder(context, target)
        if (directory == null) {
            Log.w(TAG, "Backup folder $target is unavailable")
            return retryOrFail()
        }
        // The application loads bundles asynchronously on process start. Do not snapshot the
        // repository's initial empty state on a cold worker run, which drops every bundle from it.
        if (due.any { it != AutoBackupItem.KEYSTORE }) get<PatchBundleRepository>().awaitReady()

        var failed = false
        due.forEach { item ->
            try {
                val hasBackup = backUp(item, directory)
                prefs(context).edit().apply {
                    if (item == AutoBackupItem.APP_ENTRIES) putLong(LAST_APP_ENTRIES_CHECK, now)
                    if (hasBackup) putLong(lastKey(item), now)
                }.apply()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // One kind the folder will not take does not cost the others their copy
                Log.w(TAG, "Backing up ${item.key} failed", error)
                failed = true
            }
        }
        return if (failed) retryOrFail() else Result.success()
    }

    private fun retryOrFail() = if (runAttemptCount < 3) Result.retry() else Result.failure()

    private suspend fun backUp(item: AutoBackupItem, directory: BackupFolder): Boolean {
        val now = System.currentTimeMillis()
        when (item) {
            AutoBackupItem.KEYSTORE -> {
                val keystore = get<KeystoreManager>()
                // Exporting one that is missing would generate a new signing key, so leave that to patching
                if (!keystore.hasKeystore()) return true
                val output = java.io.ByteArrayOutputStream()
                keystore.export(output)
                val key = output.toByteArray()
                try {
                    directory.writeKeystore(key)
                } finally {
                    key.fill(0)
                }
            }

            AutoBackupItem.EVERYTHING -> {
                val everything = everythingBackup(
                    get<PreferencesManager>(), get<PatchBundleRepository>(), get<PatchProfileRepository>(),
                    get<PatchSelectionRepository>(), get<PatchOptionsRepository>(),
                    exportFrequencies(applicationContext), folder(applicationContext)
                )
                directory.writeCopy(item, Json.encodeToString(everything.copy(managerSettings = everything.managerSettings.withoutSecrets())), now)
            }

            AutoBackupItem.PATCH_BUNDLES -> {
                val bundles = patchBundlesBackup(get<PatchBundleRepository>())
                if (bundles.exportedCount > 0) directory.writeCopy(item, Json.encodeToString(bundles.exportFile), now)
            }

            AutoBackupItem.PATCH_PROFILES -> {
                val profiles = get<PatchProfileRepository>().exportProfiles()
                if (profiles.isNotEmpty()) directory.writeCopy(item, Json.encodeToString(PatchProfileExportFile(profiles)), now)
            }

            AutoBackupItem.MANAGER_SETTINGS -> {
                val settings = managerSettingsBackup(
                    get<PreferencesManager>(), get<PatchBundleRepository>(),
                    exportFrequencies(applicationContext), folder(applicationContext)
                )
                directory.writeCopy(item, Json.encodeToString(settings.withoutSecrets()), now)
            }

            AutoBackupItem.APP_ENTRIES -> return get<AppEntryArchive>().exportAll { archive ->
                directory.writeAppEntriesCopy(archive, now)
            } > 0
        }
        return true
    }

    private fun ManagerSettingsExportFile.withoutSecrets() =
        copy(settings = settings.copy(gitHubPat = null, keystorePass = null, keystoreKeyPass = null))

    companion object {
        private const val TAG = "AutoBackup"
        private const val NAME = "upm-auto-backup"
        private const val RUN_NOW = "upm-auto-backup-now"
        private const val TREE = "tree"
        private const val SUGGESTED = "suggested"
        private const val LAST_APP_ENTRIES_CHECK = "last-check.app-entries"
        private const val TREE_FLAGS =
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        // The daily run and a run started by a change in the settings must not write the same copies
        private val runLock = Mutex()

        private fun prefs(context: Context) = context.managerStorageContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        private fun frequencyKey(item: AutoBackupItem) = "frequency.${item.key}"
        private fun lastKey(item: AutoBackupItem) = "last.${item.key}"

        /** The chosen folder: a document tree URI from the system picker, or a path from the custom one. */
        fun folder(context: Context): String? = prefs(context).getString(TREE, null)

        /** Whether [folder] came from the system picker rather than being a path. */
        fun isTree(folder: String) = folder.startsWith("${ContentResolver.SCHEME_CONTENT}:")

        /**
         * A folder from imported settings that could not be restored, such as a tree chosen on
         * another install, kept as where the picker opens to choose it again.
         */
        fun suggestedFolder(context: Context): String? = prefs(context).getString(SUGGESTED, null)

        /**
         * Whether the app can still write to the chosen folder. The user, a cleaner or a replaced
         * SD card can take the grant or storage permission away, after which every scheduled backup fails.
         */
        fun hasFolderAccess(context: Context): Boolean = folder(context)?.let { canWriteTo(context, it) } == true

        /** Whether this install can write to [folder]: a path it may write in, or a tree it holds a grant for. */
        private fun canWriteTo(context: Context, folder: String): Boolean {
            if (!isTree(folder)) return File(folder).let { it.isDirectory && it.canWrite() }
            val tree = Uri.parse(folder)
            return context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
        }

        private fun openFolder(context: Context, folder: String): BackupFolder? = if (isTree(folder)) {
            DocumentFile.fromTreeUri(context, Uri.parse(folder))?.takeIf { it.canWrite() }
                ?.let { DocumentBackupFolder(context, it) }
        } else {
            File(folder).takeIf { it.isDirectory && it.canWrite() }?.let(::PathBackupFolder)
        }

        fun frequency(context: Context, item: AutoBackupItem): AutoBackupFrequency =
            prefs(context).getString(frequencyKey(item), null)
                ?.let { stored -> AutoBackupFrequency.entries.firstOrNull { it.name == stored } }
                ?: AutoBackupFrequency.NEVER

        /** When [item] was last backed up, or 0 if it never was. */
        fun lastBackup(context: Context, item: AutoBackupItem): Long = prefs(context).getLong(lastKey(item), 0L)

        // Empty app-entry checks follow the chosen interval without claiming an archive was saved.
        private fun lastCheck(context: Context, item: AutoBackupItem): Long =
            if (item == AutoBackupItem.APP_ENTRIES) {
                prefs(context).getLong(LAST_APP_ENTRIES_CHECK, lastBackup(context, item))
            } else {
                lastBackup(context, item)
            }

        /** Calls [onChange] whenever a setting or a backup time changes, until the returned function is called. */
        fun observe(context: Context, onChange: () -> Unit): () -> Unit {
            val preferences = prefs(context)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }

        /** Backs up to the folder [uri] chosen in the system picker from now on, or nowhere if it is null. */
        fun setFolder(context: Context, uri: Uri?) {
            if (uri != null) context.contentResolver.takePersistableUriPermission(uri, TREE_FLAGS)
            storeFolder(context, uri?.toString())
        }

        /** Backs up to [directory], chosen in the custom file picker, from now on. */
        fun setFolder(context: Context, directory: File) {
            if (!directory.isDirectory || !directory.canWrite()) throw IOException("Cannot write to ${directory.path}")
            storeFolder(context, directory.absolutePath)
        }

        private fun storeFolder(context: Context, folder: String?) {
            val previous = folder(context)
            prefs(context).edit().apply {
                if (folder == null) remove(TREE) else putString(TREE, folder).remove(SUGGESTED)
            }.apply()
            // A folder no longer backed up to keeps no grant, which the system caps per app
            previous?.takeIf { it != folder && isTree(it) }?.let { releaseTree(context, Uri.parse(it)) }
            reschedule(context, runNow = folder != null)
        }

        fun setFrequency(context: Context, item: AutoBackupItem, frequency: AutoBackupFrequency) {
            prefs(context).edit().putString(frequencyKey(item), frequency.name).apply()
            reschedule(context, runNow = frequency != AutoBackupFrequency.NEVER)
        }

        /** Every kind's frequency, for settings exports to carry. */
        fun exportFrequencies(context: Context): Map<String, String> =
            AutoBackupPolicy.encodeFrequencies(AutoBackupItem.entries.associateWith { frequency(context, it) })

        /**
         * Restores the schedule a settings export carried: the [frequencies], and the [folder] when this
         * install can still write to it, see [AutoBackupPolicy.restoreFolder]. A folder it cannot write
         * to is kept as [suggestedFolder], since only the picker gives access to it again.
         */
        fun importSettings(context: Context, frequencies: Map<String, String>?, folder: String?) {
            val restored = frequencies?.let(AutoBackupPolicy::decodeFrequencies).orEmpty()
            if (restored.isNotEmpty()) {
                prefs(context).edit().apply {
                    restored.forEach { (item, frequency) -> putString(frequencyKey(item), frequency.name) }
                }.apply()
            }
            val restore = folder?.let {
                AutoBackupPolicy.restoreFolder(importedUsable = canWriteTo(context, it), currentWorks = hasFolderAccess(context))
            }
            when (restore) {
                // Reschedules, for the frequencies too
                AutoBackupPolicy.FolderRestore.USE -> return storeFolder(context, folder)
                AutoBackupPolicy.FolderRestore.SUGGEST -> prefs(context).edit().putString(SUGGESTED, folder).apply()
                AutoBackupPolicy.FolderRestore.IGNORE, null -> Unit
            }
            if (restored.isNotEmpty()) reschedule(context, runNow = true)
        }

        private fun reschedule(context: Context, runNow: Boolean) {
            val wm = WorkManager.getInstance(context)
            val active = folder(context) != null &&
                AutoBackupItem.entries.any { frequency(context, it) != AutoBackupFrequency.NEVER }
            if (!active) {
                wm.cancelUniqueWork(NAME)
                wm.cancelUniqueWork(RUN_NOW)
                return
            }
            wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.DAYS).build())
            // A kind just turned on gets its first copy now rather than on the next daily run
            if (runNow) {
                wm.enqueueUniqueWork(RUN_NOW, ExistingWorkPolicy.APPEND_OR_REPLACE,
                    OneTimeWorkRequestBuilder<AutoBackupWorker>().build())
            }
        }

        private fun releaseTree(context: Context, uri: Uri) {
            // Already gone if the user revoked it, or the provider forgot the folder
            runCatching { context.contentResolver.releasePersistableUriPermission(uri, TREE_FLAGS) }
        }
    }
}
