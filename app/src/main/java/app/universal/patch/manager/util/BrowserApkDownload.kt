package app.universal.patch.manager.util

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun awaitBrowserApk(pm: PM, packageName: String, version: String?, codes: Set<Long>, since: Long): File {
    @Suppress("DEPRECATION")
    val folder = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
    val inspected = mutableSetOf<Triple<String, Long, Long>>()
    while (true) {
        val match = withContext(Dispatchers.IO) {
            folder.listFiles().orEmpty().asSequence().filter {
                it.isFile && !it.name.startsWith('.') && it.lastModified() >= since &&
                    it.extension.lowercase() in setOf("apk", "apks", "xapk", "apkm")
            }.sortedByDescending { it.lastModified() }.take(16).firstOrNull { file ->
                val key = Triple(file.path, file.length(), file.lastModified())
                if (!inspected.add(key)) return@firstOrNull false
                val info = runCatching { pm.getPatchInputInfo(file) }.getOrNull() ?: return@firstOrNull false
                info.packageName == packageName && (version == null || info.versionName == version) &&
                    (codes.isEmpty() || pm.getVersionCode(info) in codes)
            }
        }
        if (match != null) return match
        kotlinx.coroutines.delay(2500)
    }
}
