package app.universal.patch.manager.domain.installer

import app.universal.patch.manager.util.managerStorageContext

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Lightweight content provider used to expose APK files to external installers.
 *
 * It mirrors the behaviour we relied on from [androidx.core.content.FileProvider] while avoiding
 * the XML parsing crash that occurred on some devices when launching third-party installers.
 */
class InstallerFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val columns = projection?.takeIf { it.isNotEmpty() }
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val file = buildFile(contextOrThrow(), uri)
        val cursor = MatrixCursor(columns)
        val row = Array<Any?>(columns.size) { null }
        columns.forEachIndexed { index, column ->
            row[index] = when (column) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.takeIf { it.exists() }?.length() ?: 0L
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String =
        InstallerManager.mimeTypeForExtension(buildFile(contextOrThrow(), uri).extension)

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("Read-only provider")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("Read-only provider")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw UnsupportedOperationException("Read-only provider")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw IllegalArgumentException("Only read access is supported.")
        }
        val file = buildFile(contextOrThrow(), uri)
        if (!file.exists()) {
            throw FileNotFoundException("File ${file.name} does not exist.")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun contextOrThrow(): Context = context
        ?: throw IllegalStateException("Context unavailable for InstallerFileProvider")

    companion object {
        private const val SHARE_DIR = "installer_share"
        private const val ABANDONED_SHARE_MAX_AGE_MS = 24 * 60 * 60 * 1000L

        // Installer activities may open the URI after UPM or Android has cleared the cache.
        internal fun shareDirectory(context: Context): File =
            File(context.managerStorageContext.noBackupFilesDir, SHARE_DIR)

        internal fun pruneAbandonedShares(context: Context) {
            val cutoff = System.currentTimeMillis() - ABANDONED_SHARE_MAX_AGE_MS
            shareDirectory(context).listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() in 1 until cutoff && file.delete()) {
                    runCatching {
                        context.revokeUriPermission(buildUri(context, file), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }

        fun authority(context: Context): String = "${context.packageName}.installerfileprovider"

        fun buildUri(context: Context, file: File): Uri = buildUri(context, file.name)

        fun buildUri(context: Context, fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(fileName)
                .build()

        private fun buildFile(context: Context, uri: Uri): File {
            if (uri.authority != authority(context)) {
                throw IllegalArgumentException("Unknown authority: ${uri.authority}")
            }
            val segments = uri.pathSegments
            if (segments.size != 1) {
                throw IllegalArgumentException("Unexpected path: ${uri.path}")
            }
            val fileName = segments.first()
            require(fileName != "." && ".." !in fileName && '/' !in fileName) {
                "Path traversal is not allowed."
            }

            val target = resolveShareFile(shareDirectory(context), fileName)
            if (target.isFile) return target

            // Continue to honor URIs that were already granted before the staging location changed.
            val legacyDir = File(context.managerStorageContext.cacheDir, SHARE_DIR)
            return resolveShareFile(legacyDir, fileName).takeIf { it.isFile } ?: target
        }

        private fun resolveShareFile(directory: File, fileName: String): File {
            val canonicalDir = directory.canonicalFile
            val target = File(canonicalDir, fileName).canonicalFile
            if (target.parentFile != canonicalDir) {
                throw SecurityException("Resolved path escapes share directory.")
            }
            return target
        }
    }
}
