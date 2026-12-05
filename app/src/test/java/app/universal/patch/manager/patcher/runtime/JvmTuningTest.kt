package app.universal.patch.manager.patcher.runtime

import kotlin.test.*

class JvmTuningTest {
    @Test fun usesForkForSubprocessesOnBothAbis() {
        val fork = "-Djdk.lang.Process.launchMechanism=FORK"
        assertTrue(fork in JvmTuning.options(true, 1536))
        assertTrue(fork in JvmTuning.options(false, 1024))
    }

    @Test fun aotWorksOnBothAbis() {
        val flags = listOf("-XX:AOTMode=record")
        assertTrue(JvmTuning.options(true, 1536, flags).containsAll(flags))
        assertTrue(JvmTuning.options(true, 1536, flags).none { it.contains("TieredStopAtLevel") })
        assertTrue(JvmTuning.options(false, 1024, flags).containsAll(flags))
    }

    @Test fun thirtyTwoBitUsesTieredCompilationAndChoosesCollectorByHeapSize() {
        val smallHeap = JvmTuning.options(false, 1279)
        val largeHeap = JvmTuning.options(false, 1280)
        assertTrue(smallHeap.containsAll(listOf("-XX:+TieredCompilation", "-XX:+UseG1GC")))
        assertTrue(largeHeap.containsAll(listOf("-XX:+TieredCompilation", "-XX:+UseParallelGC")))
        assertTrue(smallHeap.none { it == "-XX:+UseParallelGC" })
        assertTrue(largeHeap.none { it == "-XX:+UseG1GC" })
        for (flags in listOf(smallHeap, largeHeap)) {
            val count = flags.single { it.startsWith("-XX:CICompilerCount=") }.substringAfter('=').toInt()
            assertTrue(count in 2..3)
        }
    }

    @Test fun sixtyFourBitUsesCompactHeadersOnJdk25() {
        val flags = JvmTuning.options(true, 1536)
        assertTrue(flags.containsAll(listOf("-Djava.awt.headless=true", "-XX:TieredStopAtLevel=1", "-XX:+UseCompactObjectHeaders", "-XX:-UseDynamicNumberOfCompilerThreads")))
        val count = flags.single { it.startsWith("-XX:CICompilerCount=") }.substringAfter('=').toInt()
        assertTrue(count in 2..3)
        assertTrue(JvmTuning.options(false, 1024).none { it.contains("CompactObjectHeaders") })
    }
}
