package app.universal.patch.manager.ui.viewmodel

import android.os.Build
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.util.foreignAbis
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal class ApkArchitectureCheck(
    private val cacheDirectory: File,
    private val deviceAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()
) {
    class Warning(val apk: List<String>, val device: List<String>) {
        internal val decision = CompletableDeferred<Boolean>()
    }

    private val pending = MutableStateFlow<Warning?>(null)
    val warning = pending.asStateFlow()

    // Reserve the pick before IO. A compatible replacement never publishes a warning.
    private var current: Any? = null

    suspend fun confirm(file: File): Boolean {
        val pick = Any()
        val previous = synchronized(this) {
            current = pick
            pending.value.also { pending.value = null }
        }
        previous?.decision?.complete(false)
        try {
            val foreign = withContext(Dispatchers.IO) {
                CacheCleanupGuard.withCacheInUse {
                    // Match the worker's bytes and archive suffix without transferring ownership.
                    val input = try {
                        SharedApkFiles.resolve(file).takeIf { it === file || it.isFile }
                    } catch (_: IllegalArgumentException) {
                        null
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    }
                    input?.foreignAbis(cacheDirectory, deviceAbis, coroutineContext::ensureActive)
                }
            } ?: return false
            val request = synchronized(this) {
                if (current !== pick) return false
                if (foreign.isEmpty()) return true
                Warning(foreign, deviceAbis).also { pending.value = it }
            }
            return request.decision.await() && synchronized(this) { current === pick }
        } finally {
            synchronized(this) {
                if (current === pick) {
                    current = null
                    pending.value = null
                }
            }
        }
    }
}
