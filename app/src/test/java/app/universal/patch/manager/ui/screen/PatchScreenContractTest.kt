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

        val effect = screen.substringAfter("LaunchedEffect(step, details, allowUniversalPatches, allowIncompatible) {", "")
            .substringBefore("val activityLauncher")
        val checks = effect.substringBefore("mainVm.selectApp(", "")
        assertTrue(checks.contains("details ?: return@LaunchedEffect"))
        assertTrue(checks.contains("RepatchBlock.EMPTY ->"))
        assertTrue(checks.contains("viewModel.installedApp != app || viewModel.appliedPatches != storedSelection"))
        assertFalse(checks.contains("pendingRepatch = null"))
        assertFalse(checks.contains("scope.launch"))
        assertTrue(effect.substringAfter("mainVm.selectApp(", "").contains("pendingRepatch = null"))
    }

    @Test fun continuingPastAMissingSourceOnlySkipsTheSourceCheck() {
        val safeguards = source("InstalledAppInfoScreen")
            .substringAfter("val selection = snapshot.selection", "")
            .substringBefore("step == RepatchStep.CONFIRMED || target.remembered", "")
        assertTrue(safeguards.contains("repatchBlock("))
        assertTrue(safeguards.contains("RepatchBlock.UNIVERSAL -> showUniversalBlockedDialog = true"))
        assertTrue(safeguards.contains("patchBundleRepository::selectionHasMixedBundleTypes"))
        assertTrue(safeguards.contains("patchBundleRepository::selectionHasMixedRevancedPatcherVersions"))
    }

    @Test fun bothScreensLaunchTheCheckedTarget() {
        for (screen in listOf("InstalledAppInfoScreen", "DashboardScreen")) {
            val code = source(screen).substringAfter("val target = mainVm.repatchTarget(", "")
            assertTrue(code.substringAfter("repatchBlock(", "").substringBefore("when (block)").contains("target = target.app,"))
            val handoff = code.substringAfter("mainVm.selectApp(", "").substringBefore(")")
            assertTrue(handoff.contains("app = target.app,"))
            assertTrue(handoff.contains("resolvedRepatch = true,"))
            assertTrue(handoff.contains("repatchDownload = target.download,"))
        }
    }

    @Test fun dashboardUsesPickerRules() {
        val launch = source("DashboardScreen").substringAfter("suspend fun launchRepatch(", "")
            .substringBefore("when (block)")
        assertTrue(launch.contains("rules = pickerInstallRules(app.useMount, rootInstaller.hasRootAccess(), prefs, installerManager)"))
    }

    @Test fun detailsUsesPickerRules() {
        val launch = source("InstalledAppInfoScreen").substringAfter("val selection = snapshot.selection", "")
            .substringBefore("when (block)")
        assertTrue(launch.contains("rules = pickerInstallRules(app.useMount, viewModel.rootInstaller.hasRootAccess(), prefs, installerManager)"))
    }

    @Test fun dashboardPendingChecksPickerSelection() {
        val branch = source("DashboardScreen").substringAfter("InstalledAppAction.REPATCH -> {", "")
            .substringBefore("quickActionViewModel?.let")
        assertTrue(branch.contains("launchRepatch(actionApp, selection)"))
    }

    @Test fun dashboardDirectChecksPickerSelection() {
        val branch = source("DashboardScreen").substringAfter("if (action == InstalledAppAction.REPATCH) {", "")
            .substringBefore("return@InstalledAppsScreen")
        assertTrue(branch.contains("launchRepatch(app, selection)"))
    }

    @Test fun dashboardValidatesBeforeWarningAndHandsOffHistoryAndPayload() {
        val launch = source("DashboardScreen").substringAfter("suspend fun launchRepatch(", "")
            .substringBefore("LaunchedEffect(announcementSystemEnabled)")
        val guards = launch.substringBefore("null -> runRepatchOrWarn(app, target.remembered || confirmed, onConfirm = {", "")
        assertTrue(launch.contains("launchRepatch(app, selection, confirmed = true)"))
        assertTrue(guards.contains("repatchBlock("))
        assertTrue(guards.contains("patchBundleRepository::selectionHasMixedBundleTypes"))
        assertTrue(guards.contains("patchBundleRepository::selectionHasMixedRevancedPatcherVersions"))
        assertTrue(guards.contains("RepatchBlock.UNIVERSAL -> showQuickUniversalBlockedDialog = true"))
        val handoff = launch.substringAfter("mainVm.selectApp(", "")
        assertTrue(handoff.contains("patches = selection,"))
        assertTrue(handoff.contains("selectionPayload = app.selectionPayload,"))
        assertTrue(handoff.contains("sourceEntryKey = app.currentPackageName"))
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
