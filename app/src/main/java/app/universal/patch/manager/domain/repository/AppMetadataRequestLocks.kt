package app.universal.patch.manager.domain.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** Deduplicate an app's name/icon lookup without blocking unrelated packages. */
internal class AppMetadataRequestLocks {
    // Take this before the package lock so visible rows can pass queued label lookups.
    private val prefetch = Semaphore(3)
    suspend fun <T> withPrefetchPermit(block: suspend () -> T): T = prefetch.withPermit { block() }

    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val entries = mutableMapOf<String, Entry>()

    suspend fun <T> withLock(packageName: String, block: suspend () -> T): T {
        val entry = synchronized(entries) {
            entries.getOrPut(packageName) { Entry() }.also { it.users++ }
        }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) {
                if (--entry.users == 0) entries.remove(packageName)
            }
        }
    }
}
