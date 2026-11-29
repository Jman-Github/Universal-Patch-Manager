package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.domain.manager.PreferencesManager
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Settings exports carry the auto-backup schedule, and older ones without it still import. */
class ManagerSettingsAutoBackupExportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun anExportCarriesTheFrequenciesAndFolder() {
        val frequencies = mapOf("keystore" to "WEEKLY", "settings" to "DAILY", "everything" to "NEVER")
        val folder = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FUPM"
        val exported = Json.encodeToString(
            ManagerSettingsExportFile(
                settings = PreferencesManager.SettingsSnapshot(),
                autoBackup = frequencies,
                autoBackupFolder = folder
            )
        )
        val imported = json.decodeFromString<ManagerSettingsExportFile>(exported)
        assertEquals(frequencies, imported.autoBackup)
        assertEquals(folder, imported.autoBackupFolder)
    }

    @Test fun anExportMadeBeforeThemHasNone() {
        val legacy = """{"version":1,"settings":{},"patchSectionStates":[]}"""
        val imported = json.decodeFromString<ManagerSettingsExportFile>(legacy)
        assertNull(imported.autoBackup)
        assertNull(imported.autoBackupFolder)
    }
}
