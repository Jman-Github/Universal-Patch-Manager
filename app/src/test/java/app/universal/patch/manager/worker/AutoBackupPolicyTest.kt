package app.universal.patch.manager.worker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoBackupPolicyTest {
    private val day = 24L * 60 * 60 * 1000
    private val hour = 60L * 60 * 1000
    private val now = 1_800_000_000_000L
    private val digest = "a".repeat(64)

    @Test fun neverIsNeverDue() {
        assertFalse(AutoBackupPolicy.isDue(AutoBackupFrequency.NEVER, 0L, now))
        assertFalse(AutoBackupPolicy.isDue(AutoBackupFrequency.NEVER, now - 365 * day, now))
    }

    @Test fun aKindNeverBackedUpIsDueAtOnce() {
        for (frequency in AutoBackupFrequency.entries - AutoBackupFrequency.NEVER) {
            assertTrue(AutoBackupPolicy.isDue(frequency, 0L, now), frequency.name)
        }
    }

    @Test fun eachFrequencyWaitsForItsPeriod() {
        assertFalse(AutoBackupPolicy.isDue(AutoBackupFrequency.DAILY, now - 12 * hour, now))
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.DAILY, now - day, now))
        assertFalse(AutoBackupPolicy.isDue(AutoBackupFrequency.WEEKLY, now - 6 * day, now))
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.WEEKLY, now - 7 * day, now))
        assertFalse(AutoBackupPolicy.isDue(AutoBackupFrequency.MONTHLY, now - 29 * day, now))
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.MONTHLY, now - 30 * day, now))
    }

    @Test fun aDailyRunThatComesEarlyStillCounts() {
        // WorkManager can start a daily run some time before a full day has passed
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.DAILY, now - day + hour, now))
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.WEEKLY, now - 7 * day + hour, now))
    }

    @Test fun aClockSetBackMakesTheBackupDue() {
        assertTrue(AutoBackupPolicy.isDue(AutoBackupFrequency.MONTHLY, now + day, now))
    }

    @Test fun copiesAreFoundPerKindNewestFirst() {
        val names = listOf(
            "upm-settings-1700000000000-$digest.json",
            "upm-settings-1800000000000-$digest.json",
            "upm-settings-1800000000000-$digest.json",
            "upm-everything-1900000000000-$digest.json",
            "upm-settings-1800000000000-$digest (1).json",
            "upm-keystore-$digest.keystore",
            "notes.txt"
        )
        assertEquals(
            listOf("upm-settings-1800000000000-$digest.json", "upm-settings-1700000000000-$digest.json"),
            AutoBackupPolicy.copiesOf(AutoBackupItem.MANAGER_SETTINGS, names)
        )
        assertEquals(listOf("upm-everything-1900000000000-$digest.json"), AutoBackupPolicy.copiesOf(AutoBackupItem.EVERYTHING, names))
        assertEquals(emptyList(), AutoBackupPolicy.copiesOf(AutoBackupItem.PATCH_PROFILES, names))
    }

    @Test fun aCopyIsSkippedOnlyWhenTheNewestHoldsTheSameContent() {
        val other = "b".repeat(64)
        val copies = listOf("upm-bundles-1800000000000-$digest.json", "upm-bundles-1700000000000-$other.json")
        assertTrue(AutoBackupPolicy.isUnchanged(copies, digest))
        assertFalse(AutoBackupPolicy.isUnchanged(copies, other))
        assertFalse(AutoBackupPolicy.isUnchanged(emptyList(), digest))
    }

    @Test fun theNewestCopiesAreKept() {
        val copies = (10 downTo 1).map { AutoBackupPolicy.copyName(AutoBackupItem.PATCH_PROFILES, 1_700_000_000_000L + it, digest) }
        // With the copy about to be written, the folder keeps KEEP_COPIES of them
        val pruned = AutoBackupPolicy.toPrune(copies)
        assertEquals(copies.drop(AutoBackupPolicy.KEEP_COPIES - 1), pruned)
        assertEquals(AutoBackupPolicy.KEEP_COPIES, copies.size - pruned.size + 1)
        assertEquals(emptyList(), AutoBackupPolicy.toPrune(copies.take(3)))
    }

    @Test fun frequenciesSurviveASettingsExport() {
        val frequencies = AutoBackupItem.entries.associateWith { item ->
            AutoBackupFrequency.entries[item.ordinal % AutoBackupFrequency.entries.size]
        }
        assertEquals(frequencies, AutoBackupPolicy.decodeFrequencies(AutoBackupPolicy.encodeFrequencies(frequencies)))
    }

    @Test fun anExportFromAnotherVersionRestoresWhatThisOneKnows() {
        assertEquals(
            mapOf(AutoBackupItem.KEYSTORE to AutoBackupFrequency.WEEKLY),
            AutoBackupPolicy.decodeFrequencies(
                mapOf("keystore" to "WEEKLY", "settings" to "HOURLY", "plugins" to "DAILY")
            )
        )
    }

    @Test fun anImportedFolderThisInstallCanWriteToIsRestored() {
        assertEquals(AutoBackupPolicy.FolderRestore.USE, AutoBackupPolicy.restoreFolder(importedUsable = true, currentWorks = false))
        // As any imported setting, it replaces the one chosen here
        assertEquals(AutoBackupPolicy.FolderRestore.USE, AutoBackupPolicy.restoreFolder(importedUsable = true, currentWorks = true))
    }

    @Test fun anImportedFolderWithoutAccessNeverReplacesOneThatWorks() {
        assertEquals(AutoBackupPolicy.FolderRestore.IGNORE, AutoBackupPolicy.restoreFolder(importedUsable = false, currentWorks = true))
    }

    @Test fun anImportedFolderWithoutAccessIsOfferedToChooseAgain() {
        assertEquals(AutoBackupPolicy.FolderRestore.SUGGEST, AutoBackupPolicy.restoreFolder(importedUsable = false, currentWorks = false))
    }

    @Test fun copyNamesMatchTheirOwnPattern() {
        for (item in AutoBackupItem.entries - AutoBackupItem.KEYSTORE) {
            val name = AutoBackupPolicy.copyName(item, now, digest)
            assertEquals(listOf(name), AutoBackupPolicy.copiesOf(item, listOf(name)), item.name)
        }
    }
}
