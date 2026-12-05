/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */
package app.universal.patch.manager.patcher.runtime.jvm

// Code adapted from Morphe, see third-party/NOTICE.txt for more information.
// https://github.com/MorpheApp/morphe-manager/pull/1565

import java.io.File

internal object EmbeddedJvm {
    init { System.loadLibrary("process_spawner") }

    /** Start the child on the same thread that will wait for it. */
    fun spawn(command: List<String>, eventsFd: Int, outputFd: Int, libraryDirectory: String): Int {
        val environment = System.getenv() + mapOf(
            "LD_LIBRARY_PATH" to libraryDirectory,
            "FONTCONFIG_FILE" to "${File(libraryDirectory).parent}/conf/fonts/fonts.conf"
        )
        val entries = environment.map { (key, value) -> "$key=$value" }.toTypedArray()
        return spawnProcess(command.toTypedArray(), entries, intArrayOf(eventsFd), outputFd)
    }

    /** Returns the exit code, 128 plus the terminating signal, or a negative errno. */
    external fun waitProcess(pid: Int, noHang: Boolean = false): Int

    private external fun spawnProcess(command: Array<String>, environment: Array<String>, keepFds: IntArray, outputFd: Int): Int
}
