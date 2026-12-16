package app.universal.patch.manager.ui.viewmodel

import androidx.compose.runtime.saveable.SaverScope
import app.universal.patch.manager.patcher.logger.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PatcherLogSaverTest {
    private val scope = SaverScope { true }

    private fun save(logs: MutableList<Pair<LogLevel, String>>) = with(patcherLogSaver) {
        requireNotNull(scope.save(logs)) as Array<*>
    }

    private fun restore(saved: Any) = requireNotNull(patcherLogSaver.restore(saved))

    @Test fun smallLogsRoundTripWithoutNoticeOrReformatting() {
        val logs = mutableListOf(LogLevel.INFO to "", LogLevel.WARN to "a:b\nsecond line", LogLevel.ERROR to "[WARN]: text")
        assertTrue(restore(save(mutableListOf())).isEmpty())
        assertEquals(logs, restore(save(logs)))
    }

    @Test fun savingAtTheLiveHardLimitKeepsOnlyTheNewest128WithoutChangingLiveExport() {
        val logs = MutableList(12_000) { index -> LogLevel.INFO to "entry $index" }
        val before = logs.toList()
        val encoded = save(logs)
        assertTrue(encoded.all { it is String })
        val restored = restore(encoded)
        assertEquals(129, restored.size) // up to 128 real entries plus the restore-only notice
        assertEquals(before.takeLast(128), restored.drop(1))
        assertTrue(restored.first().second.contains("log lines were omitted from saved state"))
        assertEquals(before, logs)
        // Repeated background/restore cycles must not accumulate notices or lose another entry.
        assertEquals(restored, restore(save(restored)))
        restored += LogLevel.WARN to "after restore"
        assertEquals(listOf(restored.first()) + restored.takeLast(128), restore(save(restored)))
    }

    @Test fun messageBudgetKeepsWholeNewestEntriesAndCountsUtf16Units() {
        val newest = LogLevel.WARN to "\uD83D\uDE80".repeat(6_000) // 12,000 UTF-16 units
        val boundary = LogLevel.ERROR to "x".repeat(4_384)
        val logs = mutableListOf(LogLevel.INFO to "x", boundary, newest)
        assertEquals(listOf(boundary, newest), restore(save(logs)).drop(1))
        assertEquals(logs.drop(1), restore(save(logs.drop(1).toMutableList()))) // exactly 16 Ki units: no notice
        logs[1] = LogLevel.INFO to (boundary.second + "x")
        assertEquals(listOf(newest), restore(save(logs)).drop(1))
    }

    @Test fun oldAutoSavedPairsRestoreInFullAndUseTheBoundOnTheNextSave() {
        val legacy = ArrayList(List(512) { LogLevel.ERROR to "legacy $it" })
        val live = restore(legacy)
        assertEquals(legacy, live)
        live += LogLevel.INFO to "new"
        val restored = restore(save(live))
        assertEquals(live.takeLast(128), restored.drop(1))
        assertTrue(restored.first().second.contains("omitted"))
    }
}
