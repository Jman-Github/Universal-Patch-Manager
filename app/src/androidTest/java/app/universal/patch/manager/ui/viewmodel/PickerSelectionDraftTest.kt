package app.universal.patch.manager.ui.viewmodel

import android.os.Parcel
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PickerSelectionDraftTest {
    private val original = mapOf(1 to setOf("old"))

    @Test fun editsAndResetsSurviveRecreation() {
        val handle = SavedStateHandle()
        val draft = PickerSelectionDraft(handle, "test.app")
        assertEquals(original, draft.restore(original))
        val edited = mapOf(1 to setOf("new"))
        draft.save(edited)
        draft.resetBundles = setOf(1, 7)
        draft.resetOptionPatches = mapOf(3 to setOf("MOBILE"))
        val restored = PickerSelectionDraft(roundTrip(handle), "test.app")
        assertEquals(edited, restored.restore(original))
        assertEquals(setOf(1, 7), restored.resetBundles)
        assertEquals(mapOf(3 to setOf("MOBILE")), restored.resetOptionPatches)
    }

    @Test fun defaultsAndEmptySelectionStayDistinct() {
        val handle = SavedStateHandle()
        val draft = PickerSelectionDraft(handle, "test.app")
        draft.save(null)
        assertNull(PickerSelectionDraft(roundTrip(handle), "test.app").restore(original))
        draft.save(emptyMap())
        assertEquals(emptyMap<Int, Set<String>>(), PickerSelectionDraft(roundTrip(handle), "test.app").restore(original))
    }

    @Suppress("DEPRECATION")
    private fun roundTrip(state: SavedStateHandle): SavedStateHandle {
        val bundle = bundleOf(*state.keys().map { it to state.get<Any?>(it) }.toTypedArray())
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.setDataPosition(0)
            val restored = requireNotNull(parcel.readBundle(javaClass.classLoader))
            SavedStateHandle(restored.keySet().associateWith { restored.get(it) })
        } finally {
            parcel.recycle()
        }
    }
}
