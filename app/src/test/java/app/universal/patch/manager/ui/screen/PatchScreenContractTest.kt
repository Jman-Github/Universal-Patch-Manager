package app.universal.patch.manager.ui.screen

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PatchScreenContractTest {
    @Test fun repatchConfirmationWaitsForFreshDetailsOnTheSameEntryAndTarget() {
        val screen = source("InstalledAppInfoScreen")
        val owner = screen.substringAfter("var pendingRepatch by remember(", "").substringBefore(") {")
        assertTrue(owner.contains("installedAppState?.currentPackageName"))
        assertTrue(owner.contains("installedAppState?.originalPackageName"))
        assertTrue(screen.contains("onDismiss = { pendingRepatch = null }"))
        assertTrue(screen.contains("onConfirm = { pendingRepatch = RepatchStep.CONFIRMED }"))

        val effect = screen.substringAfter("LaunchedEffect(step, details, allowUniversalPatches) {", "")
            .substringBefore("val activityLauncher")
        val checks = effect.substringBefore("onPatchClick(", "")
        assertTrue(checks.contains("details ?: return@LaunchedEffect"))
        assertTrue(checks.contains("selection.values.all { it.isEmpty() }"))
        assertTrue(checks.contains("viewModel.installedApp != app || viewModel.appliedPatches != storedSelection"))
        assertFalse(checks.contains("pendingRepatch = null"))
        assertFalse(checks.contains("scope.launch"))
        assertTrue(effect.substringAfter("onPatchClick(", "").contains("pendingRepatch = null"))
    }

    @Test fun continuingPastAMissingSourceOnlySkipsTheSourceCheck() {
        val safeguards = source("InstalledAppInfoScreen")
            .substringAfter("val selection = snapshot.selection", "")
            .substringBefore("step == RepatchStep.CONFIRMED || withContext", "")
        assertTrue(safeguards.contains("!allowUniversalPatches && snapshot.containsUniversalPatches"))
        assertTrue(safeguards.contains("selectionHasMixedBundleTypes(selection)"))
        assertTrue(safeguards.contains("selectionHasMixedRevancedPatcherVersions(selection)"))
    }

    @Test fun requiredOptionsShowLabelsButKeyRowsBySelectionId() {
        val row = source("RequiredOptionsScreen")
            .substringAfter("items(patches, key = { it.name }) {", "")
            .substringBefore("vm.getOptions")
        assertTrue(row.contains("ListHeader(it.displayName)"))
    }

    private fun source(screen: String): String = sequenceOf("app/src/main", "src/main")
        .map { File("$it/java/app/universal/patch/manager/ui/screen/$screen.kt") }
        .first { it.isFile }.readText()
}
