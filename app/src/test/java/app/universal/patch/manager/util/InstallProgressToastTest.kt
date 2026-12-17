package app.universal.patch.manager.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InstallProgressToastTest {
    private val customIcon = ManagerAppIcon.entries.first { it != ManagerAppIcon.DEFAULT }

    @Test fun customProgressPausesForSystemUiAndResumesWithTheSameIcon() {
        for (sdk in listOf(30, 36)) {
            fun appearance(resumed: Boolean, focused: Boolean) =
                installProgressToastAppearance(customIcon, sdk, resumed, focused)
            assertEquals(ToastAppearance(customIcon), appearance(true, true))
            assertNull(appearance(true, false))
            assertNull(appearance(false, false))
            assertNull(appearance(false, true))
            assertEquals(ToastAppearance(customIcon), appearance(true, true))
        }
    }

    @Test fun backgroundNativeToastIsNotConfusedWithSuppressedCustomToast() {
        assertEquals(ToastAppearance(null), installProgressToastAppearance(null, 36, resumed = false, focused = false))
    }

    @Test fun legacyAndroidRetainsItsCustomIconInTheBackground() {
        assertEquals(ToastAppearance(customIcon), installProgressToastAppearance(customIcon, 29, resumed = false, focused = false))
    }
}
