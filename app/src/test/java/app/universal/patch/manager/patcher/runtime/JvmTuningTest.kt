package app.universal.patch.manager.patcher.runtime

import kotlin.test.*

class JvmTuningTest {
    @Test fun aotWorksOnBothAbis() {
        val flags = listOf("-XX:AOTMode=record")
        assertTrue(JvmTuning.options(true, flags).containsAll(flags))
        assertTrue(JvmTuning.options(true, flags).none { it.contains("TieredStopAtLevel") })
        assertTrue(JvmTuning.options(false, flags).containsAll(flags))
    }

    @Test fun thirtyTwoBitUsesSerialGcAndCapsTheCodeCache() {
        val flags = JvmTuning.options(false)
        assertTrue(flags.containsAll(listOf("-Djava.awt.headless=true", "-XX:+UseSerialGC", "-XX:ReservedCodeCacheSize=64m", "-XX:-UseDynamicNumberOfCompilerThreads")))
        val count = flags.single { it.startsWith("-XX:CICompilerCount=") }.substringAfter('=').toInt()
        assertTrue(count in 1..3)
    }

    @Test fun sixtyFourBitUsesCompactHeadersOnJdk25() {
        val flags = JvmTuning.options(true)
        assertTrue(flags.containsAll(listOf("-Djava.awt.headless=true", "-XX:TieredStopAtLevel=1", "-XX:+UseCompactObjectHeaders", "-XX:-UseDynamicNumberOfCompilerThreads")))
        val count = flags.single { it.startsWith("-XX:CICompilerCount=") }.substringAfter('=').toInt()
        assertTrue(count in 2..3)
        assertTrue(JvmTuning.options(false).none { it.contains("CompactObjectHeaders") })
    }
}
