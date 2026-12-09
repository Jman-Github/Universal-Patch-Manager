/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.domain.repository

import android.util.Log
import java.io.File

private const val LOG_TAG = "BundleLoadGuard"

/**
 * Keeps a patch bundle that cannot be read from taking the launch down with it.
 *
 * Reading a bundle runs its dex inside this process, so a fault in it arrives as a native signal
 * no catch block can reach: the process disappears without a stack trace and without naming the
 * bundle responsible. The marker identifies which file was being read when the manager exited.
 */
class PatchBundleLoadGuard(
    private val bundlesDir: File,
) {
    private val ledgerFile = bundlesDir.resolve(LEDGER_FILE)

    // Guards the strike table and the ledger it is written to. Reads run outside it, so a reload
    // and a patcher run never wait on each other for the length of a dex load
    private val lock = Any()
    private val readers = java.util.concurrent.ConcurrentHashMap<Int, Any>()
    private val strikes = mutableMapOf<Int, Strike>()
    private var prepared = false

    /**
     * Settles the on-disk state left by earlier runs. Must run before the first bundle is read.
     */
    fun prepare() = synchronized(lock) {
        if (prepared) return@synchronized
        prepared = true

        strikes.putAll(readLedger())
        recordInterruptedLoads()
    }

    /**
     * Reads a bundle with [uid] attributed on disk, so a native death inside [load] is traced back
     * to it on the next launch. Throws [PatchBundleHeldBackException] once it has done so twice.
     */
    fun <T> read(uid: Int, patchesJar: File, load: () -> T): T =
        synchronized(readers.computeIfAbsent(uid) { Any() }) { readMarked(uid, patchesJar, load) }

    /** Cached metadata must respect the same holdback as a live read. */
    internal fun checkReadable(uid: Int, patchesJar: File) = checkStamp(uid, stampOf(patchesJar))

    private fun checkStamp(uid: Int, stamp: String) {
        synchronized(lock) {
            val strike = strikes[uid]
            if (strike != null) {
                if (strike.stamp != stamp) {
                    // A replaced bundle ships a different dex and gets a cache of its own, so
                    // the old file's crashes say nothing about this one
                    strikes.remove(uid)
                    writeLedger()
                } else if (strike.count >= HELD_BACK_AFTER) {
                    throw PatchBundleHeldBackException(uid)
                }
            }
        }
    }

    private fun <T> readMarked(uid: Int, patchesJar: File, load: () -> T): T {
        val stamp = stampOf(patchesJar)
        checkStamp(uid, stamp)
        val marker = inFlightFileFor(uid)
        runCatching { marker.writeText(stamp) }
            .onFailure { Log.e(LOG_TAG, "Could not mark bundle $uid as loading", it) }

        try {
            return load().also {
                synchronized(lock) {
                    if (strikes.remove(uid) != null) writeLedger()
                }
            }
        } finally {
            runCatching { marker.delete() }
        }
    }

    /**
     * Drops what is remembered about [uid], for a bundle that is being taken off disk.
     */
    fun forget(uid: Int) = synchronized(lock) {
        if (strikes.remove(uid) != null) writeLedger()
    }

    /**
     * Turns every read that never finished into a strike against the bundle it was reading.
     */
    private fun recordInterruptedLoads() {
        val markers = bundlesDir.listFiles { file -> file.name.startsWith(IN_FLIGHT_PREFIX) }
        markers?.forEach { marker ->
            val uid = marker.name.removePrefix(IN_FLIGHT_PREFIX).toIntOrNull()
            val stamp = runCatching { marker.readText() }.getOrNull()?.trim().orEmpty()
            runCatching { marker.delete() }
            if (uid == null) return@forEach

            val previous = strikes[uid]?.takeIf { it.stamp == stamp }
            val count = (previous?.count ?: 0) + 1
            strikes[uid] = Strike(count, stamp)

            // A process can also die mid-read because the user swiped it away or the system
            // reclaimed it, so one interrupted read is not yet a verdict on the bundle
            Log.w(
                LOG_TAG,
                "Bundle $uid was being read when the previous process died ($count of $HELD_BACK_AFTER)"
            )
        }

        if (!markers.isNullOrEmpty()) writeLedger()
    }

    private fun readLedger(): Map<Int, Strike> {
        val lines = runCatching { ledgerFile.readLines() }.getOrNull() ?: return emptyMap()
        return lines.mapNotNull { line ->
            val parts = line.split('|')
            if (parts.size != 3) return@mapNotNull null
            val uid = parts[0].toIntOrNull() ?: return@mapNotNull null
            val count = parts[1].toIntOrNull() ?: return@mapNotNull null
            uid to Strike(count, parts[2])
        }.toMap()
    }

    private fun writeLedger() {
        runCatching {
            if (strikes.isEmpty()) {
                ledgerFile.delete()
                return@runCatching
            }

            ledgerFile.writeText(
                strikes.entries.joinToString("\n") { (uid, strike) ->
                    "$uid|${strike.count}|${strike.stamp}"
                }
            )
        }.onFailure { Log.e(LOG_TAG, "Could not record bundle read failures", it) }
    }

    private fun inFlightFileFor(uid: Int) = bundlesDir.resolve("$IN_FLIGHT_PREFIX$uid")

    /** Identifies the version of [patchesJar] on disk, which changes whenever the file is replaced. */
    fun stampOf(patchesJar: File) =
        runCatching { "${patchesJar.lastModified()}-${patchesJar.length()}" }.getOrDefault("unknown")

    private data class Strike(val count: Int, val stamp: String)

    private companion object {
        const val IN_FLIGHT_PREFIX = "reading-"
        const val LEDGER_FILE = "read-failures"

        /** Interrupted reads of the same file tolerated before the bundle is held back. */
        const val HELD_BACK_AFTER = 2
    }
}

/**
 * Thrown in place of reading a bundle that has already killed the process from the same file.
 */
class PatchBundleHeldBackException(val uid: Int) : Exception(
    "Bundle $uid killed the process while loading and will not be read again until it changes"
)
