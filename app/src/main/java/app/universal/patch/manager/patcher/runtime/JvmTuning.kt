/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */
package app.universal.patch.manager.patcher.runtime

// Code adapted from Morphe, see third-party/NOTICE.txt for more information.
// https://github.com/MorpheApp/morphe-manager/pull/1246
// https://github.com/MorpheApp/morphe-manager/pull/1302

// https://github.com/MorpheApp/morphe-manager/pull/1565

internal object JvmTuning {
    private const val PARALLEL_GC_MINIMUM_HEAP_MB = 1280

    fun options(is64Bit: Boolean, heapLimitMb: Int, aot: List<String> = emptyList()): List<String> {
        val tuning = if (is64Bit) {
            listOfNotNull("-XX:TieredStopAtLevel=1".takeIf { aot.isEmpty() }, "-XX:+UseCompactObjectHeaders")
        } else if (heapLimitMb >= PARALLEL_GC_MINIMUM_HEAP_MB) {
            listOf("-XX:+TieredCompilation", "-XX:+UseParallelGC")
        } else {
            // G1 can grow the old generation as needed under a small heap limit.
            listOf("-XX:+TieredCompilation", "-XX:+UseG1GC",
                "-XX:InitiatingHeapOccupancyPercent=80", "-XX:-G1UseAdaptiveIHOP", "-XX:MaxGCPauseMillis=2000")
        }
        val threads = (java.lang.Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 3)
        return listOf(
            "-Djava.awt.headless=true",
            // POSIX_SPAWN needs jspawnhelper, which the app-private JVM image cannot execute.
            "-Djdk.lang.Process.launchMechanism=FORK",
            "-XX:CICompilerCount=$threads",
            "-XX:-UseDynamicNumberOfCompilerThreads"
        ) + tuning + aot
    }
}
