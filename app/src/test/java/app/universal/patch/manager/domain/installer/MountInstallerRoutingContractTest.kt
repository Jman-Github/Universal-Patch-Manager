package app.universal.patch.manager.domain.installer

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.installer.root.RootMountPhase
import app.universal.patch.manager.domain.installer.root.RootMountResult
import app.universal.patch.manager.domain.installer.root.RootRecoveryState
import app.universal.patch.manager.domain.installer.root.requireSuccess
import app.universal.patch.manager.ui.screen.DashboardRemoval
import app.universal.patch.manager.ui.screen.dashboardActionKey
import app.universal.patch.manager.ui.screen.dashboardInstallKey
import app.universal.patch.manager.ui.screen.dashboardRemoval
import app.universal.patch.manager.ui.screen.matchesDashboardStore
import app.universal.patch.manager.ui.viewmodel.DashboardMountIndicators
import app.universal.patch.manager.ui.viewmodel.InstalledAppInfoViewModel
import app.universal.patch.manager.ui.viewmodel.publishSavedMount
import app.universal.patch.manager.ui.viewmodel.reportMountRecovery
import app.universal.patch.manager.ui.viewmodel.savedMountActivated
import app.universal.patch.manager.ui.viewmodel.withSavedMountRefreshOnFailure
import app.universal.patch.manager.util.PLAY_STORE_INSTALLER_PACKAGE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MountInstallerRoutingContractTest {
    @Test
    fun `saved downgrade approval cannot publish a previous mount as the new install`() = runBlocking {
        val stock = app.universal.patch.manager.domain.installer.root.RootPackageState("example.app", 0, true)
        val approval = app.universal.patch.manager.domain.installer.root.SavedDowngradeApproval(
            stock, "patch", "stock", emptyList()
        )
        val prompt = RootMountResult.RequiresDowngradeConfirmation("confirm", approval)
        var prompted = false
        assertFalse(savedMountActivated(
            execute = { prompt },
            probe = { error("The old mount is not proof of the new installation") },
            onDowngrade = { prompted = it == approval }
        ))
        assertTrue(prompted)
    }

    @Test
    fun `saved installer routes version changes through verified stock replacement`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val install = detail.substringAfter("is InstallerManager.InstallPlan.Mount -> {")
            .substringBefore("is InstallerManager.InstallPlan.RootPlayStore -> {")
        assertTrue(install.contains("withSavedInstallStock("), "Saved install only switches builds")
        assertFalse(install.contains("if (!isInstalledOnDevice)"))
        assertTrue(detail.contains("filesystem.findOriginalAppFiles("))
        assertTrue(detail.contains("RootMountOperation.REPLACE_STOCK_AND_MOUNT"))
        assertTrue(detail.contains("pendingSavedDowngrade"))
    }

    @Test
    fun `authorized automatic root installs observe completion while the screen is stopped`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        assertTrue(patcher.contains("_patcherSucceeded.observeForever(autoMountObserver)"),
            "Mount waits for the screen to resume")
        assertTrue(patcher.contains("_patcherSucceeded.removeObserver(autoMountObserver)"))
        assertTrue(patcher.contains("usingMountInstall && input.autoInstall"))
        assertTrue(patcher.substringAfter("val autoMountObserver").substringBefore("\n    }")
            .contains("maybeAutoInstall()"))
    }

    @Test
    fun `root install jobs keep foreground priority without replaying transactions from intents`() {
        val service = source("service/RootMountTaskService.kt")
        assertTrue(service.contains("START_NOT_STICKY"))
        assertTrue(service.contains("job.invokeOnCompletion"))
        assertTrue(service.contains("if (jobs.isEmpty())"))
        assertFalse(service.contains("rootMountCoordinator.execute("))
        for (caller in listOf(
            "ui/viewmodel/PatcherViewModel.kt", "ui/viewmodel/InstalledAppInfoViewModel.kt",
            "ui/viewmodel/SignatureMetadataInjectorViewModel.kt", "domain/batch/BatchPatchCoordinator.kt"
        )) assertTrue(source(caller).contains("RootMountTaskService.protect("), caller)
    }

    @Test
    fun `installer tokens must match the patch mode`() {
        assertTrue(installerTokenMatchesPatchMode(InstallerManager.Token.AutoSaved, true))
        assertTrue(installerTokenMatchesPatchMode(InstallerManager.Token.RootPlayStore, true))
        assertFalse(installerTokenMatchesPatchMode(InstallerManager.Token.Internal, true))
        assertFalse(installerTokenMatchesPatchMode(InstallerManager.Token.Shizuku, true))
        assertFalse(installerTokenMatchesPatchMode(InstallerManager.Token.AutoSaved, false))
        assertFalse(installerTokenMatchesPatchMode(InstallerManager.Token.RootPlayStore, false))
        assertTrue(installerTokenMatchesPatchMode(InstallerManager.Token.Internal, false))
        assertTrue(installerTokenMatchesPatchMode(InstallerManager.Token.Shizuku, false))
    }

    @Test
    fun `choose per install ignores saved profiles but keeps explicit automation`() {
        assertFalse(shouldUseConfiguredInstallerWithoutPrompt(true))
        assertTrue(shouldUseConfiguredInstallerWithoutPrompt(false))
        assertFalse(
            shouldApplyProfileInstallerPreference(
                chooseInstallerPerInstall = true,
                installerMatchesPatchMode = true
            )
        )
        assertTrue(
            shouldApplyProfileInstallerPreference(
                chooseInstallerPerInstall = false,
                installerMatchesPatchMode = true
            )
        )
        assertFalse(
            shouldApplyProfileInstallerPreference(
                chooseInstallerPerInstall = false,
                installerMatchesPatchMode = false
            )
        )

        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val patcherScreen = source("ui/screen/PatcherScreen.kt")
        val selectedApp = source("ui/viewmodel/SelectedAppInfoViewModel.kt")
        val batchResolver = source("domain/batch/BatchPlanResolver.kt")
        val batchCoordinator = source("domain/batch/BatchPatchCoordinator.kt")
        val batchScreen = source("ui/screen/BatchPatcherScreen.kt")
        val maybeAutoInstall = patcher
            .substringAfter("fun maybeAutoInstall()")
            .substringBefore("fun installWithToken(")
        val batchRunCompletion = batchCoordinator
            .substringAfter("val afterPatch = mutableState.value ?: return")
            .substringBefore("} catch (cancelled: CancellationException)")
        val batchInstallAll = batchCoordinator
            .substringAfter("fun installAll(forceShizuku: Boolean = false)")
            .substringBefore("private suspend fun installAllItems(")
        val installClick = patcherScreen
            .substringAfter("viewModel.isInstalling -> viewModel.cancelInstall()")
            .substringBefore("else -> viewModel.install()")
        val mountRequestedFor = batchResolver
            .substringAfter("private fun mountRequestedFor(")
            .substringBefore("private suspend fun applyBatchAvailability(")

        assertTrue(
            installClick.indexOf("chooseInstallerPerInstall ->") <
                installClick.indexOf("viewModel.hasProfileInstallerPreference ->")
        )
        assertTrue(patcher.contains("profileInstallerToken != null &&"))
        assertTrue(patcher.contains("installerMatchesPatchMode = hasProfileInstallerPreference"))
        val automaticShizukuBranch =
            "!usingMountInstall && prefs.autoInstallWithShizuku.getBlocking()"
        assertFalse(
            maybeAutoInstall.substringBefore("val token = when")
                .contains("shouldUseConfiguredInstallerWithoutPrompt")
        )
        assertTrue(maybeAutoInstall.contains(automaticShizukuBranch))
        assertTrue(
            maybeAutoInstall.indexOf("shouldApplyProfileInstallerPreference(") <
                maybeAutoInstall.indexOf(automaticShizukuBranch)
        )
        assertTrue(selectedApp.contains("shouldApplyProfileInstallerPreference("))
        assertTrue(batchResolver.contains("shouldApplyProfileInstallerPreference("))
        assertTrue(batchRunCompletion.contains("shouldUseConfiguredInstallerWithoutPrompt("))
        assertTrue(batchInstallAll.contains("!forceShizuku &&"))
        assertTrue(batchInstallAll.contains("shouldUseConfiguredInstallerWithoutPrompt("))
        assertTrue(batchScreen.contains("enabled = allowBulkInstall"))
        assertTrue(batchScreen.contains("allowBulkInstall &&"))
        assertTrue(
            mountRequestedFor.indexOf("if (chooseInstallerPerInstall) return false") <
                mountRequestedFor.indexOf("installerToken?.let")
        )
    }

    @Test
    fun `choose per install only uses Play Store mode when explicitly selected`() {
        assertEquals(
            PLAY_STORE_INSTALLER_PACKAGE,
            persistedInstallerPackageName(
                installType = InstallType.MOUNT,
                selectedInstallerPackageName = PLAY_STORE_INSTALLER_PACKAGE,
                existingInstallType = null,
                existingInstallerPackageName = null
            )
        )
        assertTrue(
            usesPersistedPlayStoreMountMode(
                InstallType.MOUNT,
                PLAY_STORE_INSTALLER_PACKAGE
            )
        )
        assertNull(
            persistedInstallerPackageName(
                installType = InstallType.MOUNT,
                selectedInstallerPackageName = null,
                existingInstallType = InstallType.MOUNT,
                existingInstallerPackageName = PLAY_STORE_INSTALLER_PACKAGE
            )
        )
        assertFalse(usesPersistedPlayStoreMountMode(InstallType.MOUNT, null))
        assertNull(
            persistedInstallerPackageName(
                installType = InstallType.CUSTOM,
                selectedInstallerPackageName = null,
                existingInstallType = InstallType.MOUNT,
                existingInstallerPackageName = PLAY_STORE_INSTALLER_PACKAGE
            )
        )
        assertEquals(
            "com.example.installer",
            persistedInstallerPackageName(
                installType = InstallType.CUSTOM,
                selectedInstallerPackageName = null,
                existingInstallType = InstallType.CUSTOM,
                existingInstallerPackageName = "com.example.installer"
            )
        )

        val picker = source("ui/component/patcher/InstallPickerDialog.kt")
        val initialPlayStoreState = picker
            .substringAfter("var installAsPlayStore by remember(initialSelection)")
            .substringBefore("LaunchedEffect(visibleOptions, initialSelection)")
        val optionSelection = picker
            .substringAfter("selectedToken = option.token")
            .substringBefore("leadingContent =")

        assertFalse(initialPlayStoreState.contains("shizukuInstallAsPlayStore"))
        assertFalse(optionSelection.contains("shizukuInstallAsPlayStore"))
        assertTrue(
            picker.contains(
                "installAsPlayStore = if (installerManager.isShizukuToken(selectedToken))"
            )
        )
    }

    @Test
    fun `patched output mount compatibility rejects unsafe post patch choices`() {
        fun supports(
            patchedPackageName: String = "com.example.app",
            patchedIsCompleteSingleApk: Boolean = true,
            patchedIsSplitDependentBase: Boolean = false,
            patchedHasSigningCertificate: Boolean = true,
            installedHasSharedUserId: Boolean = false,
            hasUsableStockIdentity: Boolean = true,
            hasUsableSplitStockIdentity: Boolean = false,
            patchedVersionMatchesSource: Boolean = true
        ) = patchedOutputSupportsRootMount(
            patchedPackageName = patchedPackageName,
            originalPackageName = "com.example.app",
            patchedIsCompleteSingleApk = patchedIsCompleteSingleApk,
            patchedIsSplitDependentBase = patchedIsSplitDependentBase,
            patchedHasSigningCertificate = patchedHasSigningCertificate,
            installedHasSharedUserId = installedHasSharedUserId,
            hasUsableStockIdentity = hasUsableStockIdentity,
            hasUsableSplitStockIdentity = hasUsableSplitStockIdentity,
            patchedVersionMatchesSource = patchedVersionMatchesSource
        )

        assertTrue(supports())
        assertFalse(supports(patchedPackageName = "com.example.renamed"))
        assertFalse(supports(patchedIsCompleteSingleApk = false))
        assertFalse(
            supports(
                patchedIsCompleteSingleApk = false,
                patchedIsSplitDependentBase = true
            )
        )
        assertTrue(
            supports(
                patchedIsCompleteSingleApk = false,
                patchedIsSplitDependentBase = true,
                hasUsableSplitStockIdentity = true
            )
        )
        assertFalse(supports(patchedHasSigningCertificate = false))
        assertFalse(supports(installedHasSharedUserId = true))
        assertFalse(supports(hasUsableStockIdentity = false))
        assertFalse(supports(patchedVersionMatchesSource = false))
    }

    @Test
    fun `stock identity does not ignore a contradictory verified source`() {
        assertTrue(
            rootMountStockIdentityUsable(
                installedMatchesSourceVersion = true,
                installedHasSigningCertificate = true,
                hasStockSource = false,
                stockIdentityCompatible = false
            )
        )
        assertTrue(
            rootMountStockIdentityUsable(
                installedMatchesSourceVersion = true,
                installedHasSigningCertificate = true,
                hasStockSource = true,
                stockIdentityCompatible = true
            )
        )
        assertFalse(
            rootMountStockIdentityUsable(
                installedMatchesSourceVersion = true,
                installedHasSigningCertificate = true,
                hasStockSource = true,
                stockIdentityCompatible = false
            )
        )
        assertTrue(
            rootMountStockIdentityUsable(
                installedMatchesSourceVersion = false,
                installedHasSigningCertificate = false,
                hasStockSource = true,
                stockIdentityCompatible = true
            )
        )
        assertFalse(
            rootMountStockIdentityUsable(
                installedMatchesSourceVersion = false,
                installedHasSigningCertificate = false,
                hasStockSource = false,
                stockIdentityCompatible = false
            )
        )
    }

    @Test
    fun `compatible normal patch outputs can explicitly choose mount`() {
        assertTrue(
            installerTokenSelectableForPatchedOutput(
                InstallerManager.Token.AutoSaved,
                useMount = false,
                supportsRootMount = true
            )
        )
        assertFalse(
            installerTokenSelectableForPatchedOutput(
                InstallerManager.Token.AutoSaved,
                useMount = false,
                supportsRootMount = false
            )
        )
        assertTrue(
            installerTokenSelectableForPatchedOutput(
                InstallerManager.Token.Internal,
                useMount = false,
                supportsRootMount = true
            )
        )
        assertFalse(
            installerTokenSelectableForPatchedOutput(
                InstallerManager.Token.Internal,
                useMount = true,
                supportsRootMount = true
            )
        )
    }

    @Test
    fun `renamed packages cannot resolve to mount`() {
        val manager = source("domain/installer/InstallerManager.kt")
        assertTrue(manager.contains("buildSequence(target, sourceFile, allowMount)"))
        assertTrue(manager.contains("if (rejectMountToken(token, target, allowMount))"))
        assertTrue(manager.contains("allowMount = false"))
        assertTrue(rejectMountToken(InstallerManager.Token.AutoSaved, InstallerManager.InstallTarget.PATCHER, false))
        assertTrue(rejectMountToken(InstallerManager.Token.RootPlayStore, InstallerManager.InstallTarget.PATCHER, false))
    }

    @Test
    fun `stock installs reject root mount tokens even when mounting is allowed by default`() {
        val stock = InstallerManager.InstallTarget.UNPATCHED_APP
        val patcher = InstallerManager.InstallTarget.PATCHER
        for (token in listOf(InstallerManager.Token.AutoSaved, InstallerManager.Token.RootPlayStore)) {
            assertTrue(rejectMountToken(token, stock, allowMount = true))
            assertFalse(rejectMountToken(token, patcher, allowMount = true))
        }
        assertFalse(rejectMountToken(InstallerManager.Token.Internal, stock, allowMount = true))
        assertFalse(rejectMountToken(InstallerManager.Token.PlayStore, stock, allowMount = true))
    }

    @Test
    fun `matching stock identity avoids replacement`() {
        assertFalse(
            rootMountStockReplacementRequired(
                installedMatchesSourceVersion = true
            )
        )
        assertTrue(
            rootMountStockReplacementRequired(
                installedMatchesSourceVersion = false
            )
        )
    }

    @Test
    fun `renamed package uses configured fallback before system installer`() {
        val manager = source("domain/installer/InstallerManager.kt")
        val sequence = manager.substringAfter("private fun buildSequence(")
            .substringBefore("private fun availabilityFor(")
            .replace(Regex("\\s+"), " ")
        val rejectedPrimary = sequence.indexOf(
            "val rejectedPrimaryMount = rejectMountToken(primary, target, allowMount)"
        )
        val earlyFallback = sequence.indexOf(
            "if (rejectedPrimaryMount && fallback != primary) add(fallback)"
        )
        val internalFallback = sequence.indexOf("if (Token.Internal !in tokens) add(Token.Internal)")

        assertTrue(rejectedPrimary >= 0)
        assertTrue(earlyFallback > rejectedPrimary)
        assertTrue(internalFallback > earlyFallback)
    }

    @Test
    fun `soft reboot leaves same version stock verification to root when the app cannot see the base`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
            .substringAfter("private suspend fun performRootMount(")
            .substringAfter("val stockApks = when {")
        val sameVersion = patcher.substringAfter("appMounted ->").substringBefore("to RootMountRequest(")
        assertTrue(sameVersion.contains("listOfNotNull(installedStock)"))
        assertFalse(sameVersion.contains("install_app_fail_missing_stock"))
        assertTrue(patcher.substringBefore("appMounted ->").contains("installedSignerMatchesStockSource"))
        val saved = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
            .substringAfter("private suspend fun stockApksForRootSwitch(")
            .substringBefore("fun unmountSavedInstallation(")
        assertTrue(saved.contains("listOfNotNull("))
        assertFalse(saved.contains("install_app_fail_missing_stock"))
    }

    @Test
    fun `patcher does not treat a mounted payload as stock proof`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val rootMount = patcher.substringAfter("private suspend fun performRootMount(")
            .substringBefore("fun confirmRootDowngrade()")

        assertTrue(rootMount.contains("val appMounted ="))
        assertTrue(rootMount.contains("rootMountStockReplacementRequired("))
        assertTrue(rootMount.contains("appMounted ->"))
        assertTrue(rootMount.contains("emptyList()"))
        assertTrue(rootMount.contains("applicationInfo.sourceDir resolves through the active bind mount"))
        assertTrue(rootMount.contains("withContext(Dispatchers.IO)"))
    }

    @Test
    fun `split input uses worker resolved stock identity before mount`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val worker = source("patcher/worker/PatcherWorker.kt")
        val rootMount = patcher.substringAfter("private suspend fun performRootMount(")
            .substringBefore("fun confirmRootDowngrade()")

        assertFalse(patcher.contains("rootMountInputSupported"))
        assertTrue(worker.contains("INPUT_VERSION_NAME_KEY"))
        assertTrue(worker.contains("INPUT_VERSION_CODE_KEY"))
        assertTrue(rootMount.contains("val originalInputIsSplit"))
        assertTrue(rootMount.contains("val sourceVersionNameHint = patchedSourceVersionName"))
        assertTrue(rootMount.contains("val sourceVersionCodeHint = patchedSourceVersionCode"))
        assertTrue(rootMount.contains("val sourceVersionName = sourceVersionNameHint"))
        assertTrue(rootMount.contains("val targetVersionCode = sourceVersionCodeHint"))
        assertTrue(rootMount.contains("Patched APK source version code is unavailable"))
        assertTrue(rootMount.contains("selectedApp.version?.takeIf(String::isNotBlank)"))
        assertTrue(rootMount.contains("selectedApp.versionCode"))
        assertTrue(rootMount.contains("val installedMatchesSourceVersion ="))
        assertTrue(rootMount.contains("installedBaseInfo.versionName == sourceVersionName"))
        assertTrue(rootMount.contains("?.takeUnless { originalInputIsSplit }"))
        assertFalse(rootMount.contains("throw IllegalArgumentException(app.getString(R.string.mount_split_not_supported))"))
    }

    @Test
    fun `batch mount never guesses stock identity from patched output`() {
        val batch = source("domain/batch/BatchPatchCoordinator.kt")
        val rootMount = batch.substringAfter("private suspend fun installWithRootMount(")
            .substringBefore("private suspend fun executeRootMount(")

        assertTrue(rootMount.contains("item.version?.takeIf(String::isNotBlank)"))
        assertTrue(rootMount.contains("Patched APK source version name is unavailable"))
        assertTrue(rootMount.contains("val stockVersionCode = item.versionCode"))
        assertTrue(rootMount.contains("Patched APK source version code is unavailable"))
        assertFalse(rootMount.contains("item.version ?: patchedInfo.versionName.orEmpty()"))
        assertFalse(rootMount.contains("item.versionCode ?: patchedVersionCode"))
    }

    @Test
    fun `saved root app only rebuilds from an unambiguous saved payload`() {
        val saved = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val mountSavedPayload = saved.substringAfter("private suspend fun mountSavedPayload(")
            .substringBefore("private suspend fun stockApksForRootSwitch(")
        val committedMount = mountSavedPayload.indexOf(
            "app?.installType == InstallType.MOUNT && !rootInstaller.isAppMounted(packageName)"
        )
        val fallbackLookup = mountSavedPayload.indexOf("val fallbackPayload = savedApkFile(app)")

        assertTrue(committedMount >= 0)
        assertTrue(fallbackLookup > committedMount)
        assertTrue(mountSavedPayload.contains("operation = RootMountOperation.MOUNT_ONLY"))
        assertTrue(mountSavedPayload.contains("patchedApk = fallbackPayload?.first"))
        assertTrue(mountSavedPayload.contains("repairStockVersionCode: Long? = null"))
        assertTrue(mountSavedPayload.contains("(repairStockVersionCode ?: pm.getVersionCode(savedPackage)) == installedVersionCode"))
        assertFalse(mountSavedPayload.contains("retainedSourceMatchesInstalled"))
        assertFalse(mountSavedPayload.contains("filesystem.findOriginalAppFile("))
        assertFalse(mountSavedPayload.contains("expectedStockVersionCode"))
        assertTrue(mountSavedPayload.contains("stockApksForRootSwitch(packageName)"))
    }

    @Test
    fun `signature confirmation pins the selected row and APK through the retry`() {
        val pkg = "example.app"
        val app = InstalledApp("${pkg}__bundle_1", pkg, "1", InstallType.SAVED, 0)
        val selected = InstalledAppInfoViewModel.SignatureMismatchInstall(app, pkg, InstallerManager.Token.Internal, "first")
        val reordered = app.copy(sortOrder = 9)
        val replaced = app.copy(createdAt = app.createdAt + 1)
        assertTrue(selected.matches(app, reordered, null, "first"))
        assertTrue(selected.matches(reordered, app.copy(versionCode = 42), 42, "first"))
        assertFalse(selected.matches(app, replaced, null, "first"))
        assertFalse(selected.matches(replaced, app, null, "first"))
        assertFalse(selected.matches(app, null, null, "first"))
        assertFalse(selected.matches(app, app, null, "other"))
        assertFalse(selected.matches(app, app, null, null))

        val details = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val confirm = details.substringAfter("fun confirmSignatureMismatchInstall()").substringBefore("companion object")
        val verify = confirm.indexOf("pending.isCurrentLocked()")
        val uninstall = confirm.indexOf("runAckpineUninstall(pending.packageName)")
        val retry = confirm.indexOf("startSavedInstall(pending.token, pending)")
        assertTrue(verify >= 0 && uninstall > verify && retry > uninstall)
        val prepare = details.substringAfter("private fun startSavedInstall(").substringBefore("when (plan)")
        val recheck = prepare.indexOf("retry.requireCurrent()")
        val resolve = prepare.indexOf("installerManager.resolvePlanForToken(")
        assertTrue(recheck >= 0 && resolve > recheck && prepare.indexOf("retry?.requireCurrent(resolvedPlan)") > resolve)
    }

    @Test
    fun `a failed details probe reads the matching dashboard result without publishing it`() {
        val pkg = "example.app"
        val app = InstalledApp(pkg, pkg, "1", InstallType.MOUNT, 0)
        val states = mutableMapOf<String, Boolean>()
        val indicators = DashboardMountIndicators(states)
        indicators.updateRows(listOf(app))
        assertNull(indicators.lastKnownMount(app))
        indicators.record(pkg, true)
        val earlier = indicators.beginObservation()
        assertEquals(true, indicators.lastKnownMount(app))
        assertNull(indicators.lastKnownMount(app.copy(installType = InstallType.SAVED)))
        assertNull(indicators.lastKnownMount(app.copy(originalPackageName = "other.app")))
        assertFalse(indicators.record(pkg, false, earlier))
        assertEquals(false, indicators.lastKnownMount(app))
        indicators.record(pkg, true)
        indicators.updateRows(emptyList())
        assertNull(indicators.lastKnownMount(app))
        indicators.forget(pkg)
        indicators.updateRows(listOf(app))
        assertNull(indicators.lastKnownMount(app))
        assertTrue(states.isEmpty())

        val refresh = source("ui/viewmodel/InstalledAppInfoViewModel.kt").substringAfter("val mountedNow = if")
            .substringBefore("hasSavedCopy = savedFile != null")
        assertTrue(refresh.contains("dashboardMounts?.lastKnownMount(app)?.let { mountIndicator = it }"))
    }

    @Test
    fun `details and dashboard share only new results through the dashboard owner`() {
        val route = source("MainActivity.kt").substringAfter("composable<InstalledApplicationInfo> {")
            .substringBefore("composable<AppSelector>")
        assertTrue(route.contains("navController.getBackStackEntry(Dashboard)"))
        assertTrue(route.contains("koinViewModel<InstalledAppsViewModel>(viewModelStoreOwner = owner)"))
        assertTrue(route.contains("dashboardMounts = dashboardApps?.mountIndicators"))
        assertFalse(route.contains(".isMounted"))
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        assertTrue(detail.contains("private val mountObservations get() = dashboardMounts ?: quickMounts"))
        assertTrue(detail.contains("indicators?.detailsResult(app, verifiedPackage, value)"))
        assertTrue(detail.contains("recordMountProbe(devicePackageName, mountedNow, order)"))
        val list = source("ui/viewmodel/InstalledAppsViewModel.kt").substringAfter("val mounted = if (activeMountEntry)")
        val beforeRead = list.substringBefore("rootInstaller.isAppMounted(packageName)")
        assertTrue(beforeRead.contains("val order = mountIndicators.beginObservation()"))
        assertTrue(list.contains("mountIndicators.record(packageName, rootInstaller.isAppMounted(packageName), order)"))
        for (action in listOf("fun unmountSavedInstallation(", "fun mountOrUnmount()")) {
            val branch = detail.substringAfter(action).substringBefore("R.string.unmounted")
            assertTrue(branch.contains("reportMountRecovery { recordMountState(it, pkgName) }.requireSuccess()"))
            assertTrue(branch.contains("recordMountState(false, pkgName)"))
        }
    }

    @Test
    fun `details and dashboard keep verified stock and mount ahead of an older list probe`() {
        val pkg = "example.stock"
        val app = InstalledApp(pkg, pkg, "1", InstallType.MOUNT, 0)
        val states = mutableMapOf(pkg to true, "other.app" to false)
        val indicators = DashboardMountIndicators(states)
        val old = indicators.beginObservation()
        indicators.detailsResult(app, pkg, false)
        assertFalse(indicators.record(pkg, true, old))
        indicators.forget(pkg, old)
        assertEquals(false, states[pkg])
        indicators.detailsResult(app, "other.app", true)
        assertEquals(mapOf(pkg to false, "other.app" to false), states)
        val beforeRecovery = indicators.beginObservation()
        RootMountResult.RecoveredToPreviousMount("tx", "id").reportMountRecovery {
            indicators.detailsResult(app, pkg, it)
        }
        assertTrue(indicators.record(pkg, false, beforeRecovery))
        assertFalse(indicators.record(pkg, false, indicators.beginObservation()))
    }

    @Test
    fun `details and dashboard wait for the matching saved conversion but respect newer stock`() {
        val pkg = "example.stock"
        val saved = InstalledApp("${pkg}__bundle_1", pkg, "1", InstallType.SAVED, 0)
        val states = mutableMapOf<String, Boolean>()
        val indicators = DashboardMountIndicators(states)
        val publish = checkNotNull(indicators.detailsResult(saved, pkg, true))
        assertTrue(states.isEmpty())
        assertFalse(publish("other.app"))
        assertTrue(states.isEmpty())
        indicators.record(pkg, false, indicators.beginObservation())
        assertFalse(publish(pkg))
        assertEquals(mapOf(pkg to false), states)
        indicators.updateRows(listOf(saved))
        indicators.detailsResult(saved, pkg, true)
        assertEquals(false, states[pkg])
        val beforeRemoval = indicators.beginObservation()
        indicators.forget(pkg)
        indicators.record(pkg, true, beforeRemoval)
        assertTrue(states.isEmpty())
        indicators.updateRows(listOf(saved, saved.copy(currentPackageName = pkg, installType = InstallType.MOUNT)))
        indicators.detailsResult(saved, pkg, true)
        assertEquals(mapOf(pkg to true), states)
    }

    @Test
    fun `list refresh preserves the last mount indication on inspection failure`() {
        val refresh = source("ui/viewmodel/InstalledAppsViewModel.kt").substringAfter("val mounted = if (activeMountEntry) {")
            .substringBefore("mountIndicators.forget(packageName, order)")
        assertFalse(refresh.contains("getOrDefault(false)"))
        assertTrue(refresh.contains("mountedOnDeviceMap[packageName] ?: false"))
        assertTrue(refresh.contains("throw cancelled"))
    }

    @Test
    fun `installed stock alone does not enable the use stock action`() {
        val screen = source("ui/screen/InstalledAppsScreen.kt")
        val indicator = screen.substringAfter("val isMounted =").substringBefore("val bundleSummaries")
        assertFalse(indicator.contains("installedOnDeviceMap"), "Stock package presence is not mount evidence")
        assertFalse(indicator.contains("isInstalledOnDevice"))
        assertTrue(indicator.contains("viewModel.mountedOnDeviceMap[packageName] == true"))
        assertTrue(screen.contains("isMounted = isMounted,"))
        val action = screen.substringAfter("val mountLabel = if (isMounted) {").substringBefore("val installLabel")
        assertTrue(action.substringBefore("} else {").contains("R.string.root_mount_use_stock"))
        assertTrue(action.substringAfter("} else {").contains("R.string.mount"))
        val click = action.substringAfter("onClick = {").substringAfter("if (isMounted) {")
        assertTrue(click.substringBefore("} else {").contains("InstalledAppAction.UNINSTALL"))
        assertTrue(click.substringAfter("} else {").contains("InstalledAppAction.INSTALL_OR_UPDATE"))
    }

    @Test
    fun `dashboard forwards only observed mount changes while attached`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val refresh = detail.substringAfter("val mountedNow = if (app.installType == InstallType.MOUNT)")
            .substringBefore("hasSavedCopy = savedFile != null")
        assertTrue(refresh.contains("throw cancelled"))
        assertTrue(refresh.substringAfter("catch (_: Exception)").substringBefore("}").contains("null"))
        assertTrue(refresh.contains("mountedNow?.let { isMounted = it }"))
        assertTrue(detail.contains("quickMounts?.recordQuickState(app, value, confirmedMountPackage)"))
        assertTrue(detail.contains("private set(value) = recordMountState(value)"))
        val dashboard = source("ui/screen/DashboardScreen.kt")
        assertFalse(dashboard.contains("quickActionViewModel?.isMounted,"))
        val sync = dashboard.substringAfter("var observedQuickActions by remember(installedAppsViewModel)")
            .substringBefore("var showBundleFilePicker")
        assertTrue(sync.contains("quickActionViewModel?.let { add(it) }"))
        assertTrue(sync.contains("observedQuickActions.filterTo(this) { it.isRootMountBusy }"))
        assertTrue(sync.contains("DisposableEffect(activeQuickActions, installedAppsViewModel)"))
        assertTrue(sync.contains("observedQuickActions = activeQuickActions"))
        assertTrue(sync.substringBefore("onDispose").contains("activeQuickActions.forEach"))
        assertTrue(sync.substringAfter("onDispose").contains("activeQuickActions.forEach"))
        assertTrue(sync.contains("model.quickMounts = installedAppsViewModel.mountIndicators"))
        assertFalse(sync.contains("mountedOnDeviceMap"))
        assertTrue(sync.substringAfter("onDispose").contains("model.quickMounts = null"))
    }

    @Test
    fun `a confirmed mount cannot toggle back to stock if the probe finishes while the dialog is open`() {
        for (name in listOf("DashboardScreen", "InstalledAppInfoScreen")) {
            val screen = source("ui/screen/$name.kt")
            val confirm = screen.substringAfter("onMount = {").substringBefore("onChooseDifferentInstaller =")
            assertFalse(confirm.contains("mountOrUnmount()"), name)
            assertTrue(confirm.contains(".remountSavedInstallation()"), name)
        }
    }

    @Test
    fun `saved activation reaches the persisted package before refreshing without replacing newer observations`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val persist = detail.substringAfter("private suspend fun persistInstallMetadata(")
            .substringAfter("installedApp = updatedApp").substringBefore("refreshAppState(updatedApp)")
        assertTrue(persist.contains("sourceInstallType != InstallType.MOUNT && installType == InstallType.MOUNT"))
        assertTrue(persist.contains("persistedApp?.installType == InstallType.MOUNT"))
        val refresh = detail.substringAfter("val mountedNow = if (app.installType == InstallType.MOUNT)")
            .substringBefore("mountedNow?.let")
        assertTrue(refresh.contains("else if (isRootMountBusy)"))
        assertTrue(persist.contains("persistedApp.currentPackageName == targetPackage"))
        assertTrue(detail.contains("recordMountState(mounted, packageInfo.packageName)"))
        assertTrue(persist.contains("onSavedMountPersisted?.invoke(targetPackage)"))
        val dashboard = source("ui/screen/DashboardScreen.kt")
            .substringAfter("DisposableEffect(activeQuickActions, installedAppsViewModel)")
            .substringBefore("var showBundleFilePicker")
        assertFalse(dashboard.contains("putIfAbsent"))
        val record = detail.substringAfter("private fun recordMountState(").substringBefore("private fun recordMountProbe(")
        assertTrue(record.contains("val indicators = mountObservations"))
        assertTrue(record.contains("if (mountObservations === indicators) confirm(target)"))
        assertTrue(record.contains("if (target == verifiedPackage) confirmedMountPackage = target"))
        val probe = detail.substringAfter("private fun recordMountProbe(").substringBefore("indicators.record(")
        assertTrue(probe.contains("confirmedMountPackage == pkg"))
        assertFalse(probe.contains("dashboardMounts == null ||"))
        val staleEntry = source("ui/viewmodel/InstalledAppsViewModel.kt")
            .substringAfter("val mounted = if (activeMountEntry) {")
            .substringBefore("mountIndicators.forget(packageName, order)")
        assertTrue(staleEntry.contains("installedAppsRepository.get(packageName) == installedApp"))
        assertFalse(staleEntry.contains("installedApp.installType != InstallType.SAVED ||"))
    }

    @Test
    fun `quick actions distinguish a replacement mount from its saved model`() {
        val saved = InstalledApp("example.app", "example.app", "1", InstallType.SAVED, 0)
        val mount = saved.copy(installType = InstallType.MOUNT)
        val reordered = mount.copy(sortOrder = 1)
        assertEquals(mount.dashboardActionKey(), reordered.dashboardActionKey())
        assertEquals(mount.dashboardActionKey(), dashboardInstallKey(mount, reordered, mount))
        for (other in listOf(
            saved,
            mount.copy(version = "2"),
            mount.copy(originalPackageName = "other.app"),
            mount.copy(currentPackageName = "example.app__bundle_42")
        )) {
            assertNull(dashboardInstallKey(mount, mount, other))
            assertNull(dashboardInstallKey(mount, other, mount))
            assertNull(dashboardInstallKey(other, mount, mount))
        }
        assertNull(dashboardInstallKey(mount, null, mount))
        val dashboard = source("ui/screen/DashboardScreen.kt")
        assertTrue(dashboard.contains("viewModelStoreOwner = store"))
        assertTrue(dashboard.contains("quickInstallKey = dashboardInstallKey("))
        val direct = dashboard.substringAfter("InstalledAppAction.INSTALL_OR_UPDATE -> {")
            .substringBefore("InstalledAppAction.REPAIR_ROOT_MOUNT -> {")
        assertTrue(direct.contains("installedAppsViewModel.mountedOnDeviceMap[actionApp.currentPackageName]"))
        assertFalse(direct.contains("actionViewModel.isMounted"))
        assertTrue(direct.contains("actionViewModel.remountSavedInstallation()"))
        assertFalse(direct.contains("mountOrUnmount()"))
    }

    @Test
    fun `same version replacements invalidate the retained action and its prompt`() {
        fun selection(option: String) = PatchProfilePayload(
            listOf(
                PatchProfilePayload.Bundle(
                    bundleUid = 1,
                    patches = listOf("patch"),
                    options = mapOf("patch" to mapOf("option" to Option.SerializedValue.fromValue(option)))
                )
            )
        )
        val saved = InstalledApp(
            "example.app", "example.app", "1", InstallType.SAVED, 0,
            selectionPayload = selection("Aa"), createdAt = 1L, useMount = true, versionCode = 2L
        )
        val key = saved.dashboardActionKey()
        for (replacement in listOf(
            saved.copy(selectionPayload = selection("BB")),
            saved.copy(useMount = false),
            saved.copy(createdAt = 2L),
            saved.copy(versionCode = 3L),
            saved.copy(repatchSourcePath = "new.apk")
        )) {
            assertFalse(replacement.matchesDashboardStore(key, saved, loaded = true))
            assertFalse(replacement.matchesDashboardStore(key, null, loaded = false))
            assertNull(dashboardInstallKey(saved, replacement, saved))
            assertNull(dashboardInstallKey(saved, saved, replacement))
        }
        val legacy = saved.copy(versionCode = null)
        assertEquals(legacy.dashboardActionKey(), dashboardInstallKey(legacy, saved, legacy, 2L))
        assertNull(dashboardInstallKey(legacy, saved, legacy, 3L))
        assertEquals(key, dashboardInstallKey(saved, saved.copy(sortOrder = 1), saved))
    }

    @Test
    fun `install and uninstall invalidate the two retained dashboard models`() {
        val saved = InstalledApp("example.app", "example.app", "1", InstallType.SAVED, 0)
        val installed = saved.copy(installType = InstallType.DEFAULT)
        val savedKey = saved.dashboardActionKey()
        val installedKey = installed.dashboardActionKey()
        assertFalse(saved.matchesDashboardStore(savedKey, installed, loaded = true))
        assertFalse(saved.matchesDashboardStore(savedKey, installed, loaded = false))
        assertFalse(installed.matchesDashboardStore(installedKey, saved, loaded = true))
        assertFalse(saved.matchesDashboardStore(savedKey, null, loaded = true))
        assertTrue(saved.matchesDashboardStore(savedKey, null, loaded = false))
        assertTrue(saved.matchesDashboardStore(savedKey, saved.copy(sortOrder = 1), loaded = true))
        assertFalse(saved.copy(version = "2").matchesDashboardStore(savedKey, saved, loaded = true))
        assertFalse(saved.copy(originalPackageName = "other.app").matchesDashboardStore(savedKey, saved, loaded = true))
    }

    @Test
    fun `uninstall accepts a confirmed version code backfill but not a replacement`() {
        val selected = InstalledApp("example.app", "example.app", "1", InstallType.DEFAULT, 0)
        val refreshed = selected.copy(versionCode = 42L, sortOrder = 1)
        assertEquals(DashboardRemoval.UNINSTALL, dashboardRemoval(selected, refreshed, selected, 42L))
        assertEquals(DashboardRemoval.UNINSTALL, dashboardRemoval(selected, refreshed, refreshed))
        assertNull(dashboardRemoval(selected, refreshed, selected))
        assertNull(dashboardRemoval(selected, refreshed, selected, 43L))
        assertNull(dashboardRemoval(refreshed, refreshed.copy(versionCode = 43L), refreshed, 43L))
        val replaced = refreshed.copy(createdAt = refreshed.createdAt + 1)
        assertNull(dashboardRemoval(selected, replaced, selected, 42L))
        assertNull(dashboardRemoval(selected, refreshed, replaced, 42L))
    }

    @Test
    fun `use stock follows the selected mount and never confirms a cached saved uninstall`() {
        val saved = InstalledApp("example.app", "example.app", "1", InstallType.SAVED, 0)
        val mount = saved.copy(installType = InstallType.MOUNT, version = "2")
        assertEquals(DashboardRemoval.USE_STOCK, dashboardRemoval(mount, mount, saved))
        assertEquals(DashboardRemoval.USE_STOCK, dashboardRemoval(mount, mount, mount))
        assertEquals(DashboardRemoval.UNINSTALL, dashboardRemoval(saved, saved, saved))
        assertNull(dashboardRemoval(saved, saved, mount))
        assertNull(dashboardRemoval(saved, mount, saved))
        assertNull(dashboardRemoval(mount, saved, saved))
        assertNull(dashboardRemoval(mount, null, saved))
        assertNull(dashboardRemoval(mount, mount, mount.copy(currentPackageName = "other.app")))
    }

    @Test
    fun `quick saved activation and rollback supersede older reads but not a later removal`() {
        val pkg = "example.app"
        val mount = InstalledApp(pkg, pkg, "1", InstallType.MOUNT, 0)
        val saved = mount.copy(currentPackageName = "${pkg}__bundle_42", installType = InstallType.SAVED)
        val states = mutableMapOf(pkg to false)
        val indicators = DashboardMountIndicators(states)
        indicators.updateRows(listOf(mount, saved))
        val beforeSwitch = indicators.beginObservation()
        val publish = checkNotNull(indicators.detailsResult(saved, pkg, true))
        assertTrue(indicators.record(pkg, false, beforeSwitch))
        val beforeRecovery = indicators.beginObservation()
        RootMountResult.RecoveredToStock("tx", "diag").reportMountRecovery {
            indicators.detailsResult(saved, pkg, it)
        }
        assertFalse(indicators.record(pkg, true, beforeRecovery))
        assertFalse(publish(pkg))
        val next = checkNotNull(indicators.detailsResult(saved, pkg, true))
        indicators.forget(pkg)
        assertFalse(next(pkg))
        assertTrue(states.isEmpty())
    }

    @Test
    fun `quick state requires the confirmed package and clears only nonmount rows`() {
        val pkg = "example.app"
        val mount = InstalledApp(pkg, pkg, "1", InstallType.MOUNT, 0)
        val saved = mount.copy(installType = InstallType.SAVED)
        val states = mutableMapOf<String, Boolean>()
        val indicators = DashboardMountIndicators(states)
        indicators.updateRows(listOf(mount))
        indicators.recordQuickState(mount, true, null)
        indicators.recordQuickState(mount, true, "other.app")
        assertTrue(states.isEmpty())
        indicators.recordQuickState(mount, true, pkg)
        indicators.recordQuickState(saved, false, pkg)
        assertEquals(true, states[pkg])
        val old = indicators.beginObservation()
        indicators.updateRows(listOf(saved))
        indicators.recordQuickState(saved, false, pkg)
        indicators.record(pkg, true, old)
        assertTrue(states.isEmpty())
    }

    @Test
    fun `verified rollback reaches a cold mount row but not a saved or absent target`() {
        val pkg = "example.app"
        val mount = InstalledApp(pkg, pkg, "1", InstallType.MOUNT, 0)
        val saved = mount.copy(currentPackageName = "${pkg}__bundle_42", installType = InstallType.SAVED)
        val other = mount.copy(currentPackageName = "other.app", originalPackageName = "other.app")
        val states = mutableMapOf(other.currentPackageName to false)
        val rows = listOf(mount, saved, other)
        val indicators = DashboardMountIndicators(states)
        indicators.updateRows(listOf(saved, other))
        indicators.detailsResult(saved, pkg, true)
        indicators.updateRows(listOf(mount.copy(installType = InstallType.SAVED)))
        indicators.detailsResult(saved, pkg, true)
        indicators.updateRows(rows)
        indicators.detailsResult(saved, other.currentPackageName, true)
        indicators.recordQuickState(saved, true, null)
        assertEquals(mapOf(other.currentPackageName to false), states.toMap())
        val failure = RootMountResult.Failure(
            RootMountPhase.MOUNTING, RootRecoveryState.PREVIOUS_MOUNT, "diag", "failed switch"
        )
        failure.reportMountRecovery { indicators.detailsResult(saved, pkg, it) }
        indicators.recordQuickState(mount.copy(installType = InstallType.SAVED), false, null)
        assertEquals(mapOf(pkg to true, other.currentPackageName to false), states.toMap())
    }

    @Test
    fun `repair reports verified recovery without changing the failed operation`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val repair = detail.substringAfter("private fun repairRootMount(").substringBefore("} finally {")
        assertTrue(repair.substringAfter("RootMountOperation.RECOVER").substringBefore("when (recovery)")
            .contains("reportMountRecovery { recordMountState(it, packageName) }"))
        assertTrue(repair.contains("restored?.result?.reportMountRecovery { recordMountState(it, packageName) }"))
        assertTrue(repair.substringAfter("rootMountCoordinator.restoreCommittedPayload(")
            .substringBefore("when (val result = restored").contains("prepareSavedMountRequest(packageName, app, stockVersionCode)"),
            "Repair must offer the saved request to the coordinator before the installer fallback")
        assertTrue(repair.contains("check(mountSavedPayloadLocked(packageName, app))"))
        assertTrue(repair.contains("recordMountState(true, packageName)"))
        val execute = detail.substringAfter("private suspend fun executeSavedMount(")
            .substringBefore("fun remountSavedInstallation()")
        assertTrue(execute.contains("rootMountCoordinator.execute(request, onPhase).reportMountRecovery"))
        assertTrue(execute.contains("recordMountState(it, request.packageName)"))
        val failure = RootMountResult.Failure(
            RootMountPhase.MOUNTING, RootRecoveryState.STOCK, "diag", "mount failed"
        )
        for ((result, expected) in listOf(
            failure to false,
            failure.copy(recoveryState = RootRecoveryState.PREVIOUS_MOUNT) to true,
            failure.copy(recoveryState = RootRecoveryState.NONE) to null,
            RootMountResult.RecoveredToStock("tx", "diag") to false,
            RootMountResult.RecoveredToPreviousMount("tx", "diag") to true,
            RootMountResult.Success("cleanup") to null,
            RootMountResult.Busy(null) to null,
            RootMountResult.RequiresRepatch("changed") to null,
            RootMountResult.RequiresDowngradeConfirmation("confirm") to null
        )) {
            val updates = mutableListOf<Boolean>()
            val reported = result.reportMountRecovery { updates += it }
            assertTrue(reported === result)
            assertEquals(listOfNotNull(expected), updates.toList())
            if (result is RootMountResult.Failure) {
                val error = assertFailsWith<IllegalStateException> { reported.requireSuccess() }
                assertTrue(error.message.orEmpty().contains("mount failed"))
                assertTrue(error.message.orEmpty().contains("diag"))
            }
        }
    }

    @Test
    fun `saved mount failures show the reason supplied by the root installer`() {
        val failure = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
            .substringAfter("Failed to install saved app with root").substringBefore("} finally {")
        assertTrue(failure.contains("R.string.install_app_fail"))
        assertTrue(failure.contains("e.simpleMessage()"))
    }

    @Test
    fun `saved Play Store attribution refreshes the indicator on failure`() {
        val attribution = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
            .substringAfter("val sourceAttributionError = if (plan.installAsPlayStore) {")
            .substringBefore("} else null")
        assertTrue(attribution.contains("withSavedMountRefreshOnFailure("))
        assertTrue(attribution.contains("rootInstaller.isAppMounted(packageInfo.packageName)"))
        assertTrue(attribution.contains("recordMountState(it, packageInfo.packageName)"))
        assertTrue(attribution.contains("reinstallMountedStockAsPlayStore("))
    }

    @Test
    fun `failed stock restore refreshes only a known mount state and preserves the cause`() = runBlocking {
        for (actual in listOf(false, true, null)) {
            var mounted = true
            var probes = 0
            val failure = IllegalStateException("restore failed")
            val thrown = assertFailsWith<IllegalStateException> {
                withSavedMountRefreshOnFailure(
                    probe = {
                        probes++
                        actual ?: error("unavailable")
                    },
                    update = { mounted = it }
                ) { throw failure }
            }
            assertTrue(thrown === failure)
            assertEquals(1, probes)
            assertEquals(actual ?: true, mounted)
        }
    }

    @Test
    fun `cancelled attribution updates the indicator without replacing cancellation`() = runBlocking {
        val cancelled = CancellationException("attribution cancelled")
        var mounted = true
        assertFailsWith<CancellationException> {
            coroutineScope {
                // Check identity before coroutine stack trace recovery can wrap the cancellation.
                val thrown = assertFailsWith<CancellationException> {
                    withSavedMountRefreshOnFailure(
                        probe = {
                            yield()
                            false
                        },
                        update = { mounted = it }
                    ) {
                        cancel(cancelled)
                        throw cancelled
                    }
                }
                assertTrue(thrown === cancelled)
            }
        }
        assertFalse(mounted)
    }

    @Test
    fun `restored attribution warnings and success avoid another probe`() = runBlocking {
        var probes = 0
        for (warning in listOf(null, IllegalStateException("source not recorded"))) {
            val result = withSavedMountRefreshOnFailure(
                probe = {
                    probes++
                    true
                },
                update = { error("Unexpected update") }
            ) { warning }
            assertTrue(result === warning)
        }
        assertEquals(0, probes)
    }

    @Test
    fun `only a committed mount publishes when cancellation loses the coordinator result`() = runBlocking {
        for (phase in listOf(RootMountPhase.VERIFYING, RootMountPhase.COMPLETED)) {
            var writes = 0
            assertFailsWith<CancellationException> {
                coroutineScope {
                    savedMountActivated(
                        execute = { progress ->
                            progress(phase)
                            cancel()
                            yield()
                            error("Cancelled coordinator returned normally")
                        },
                        probe = { error("A probe cannot identify the selected variant") },
                        onCommittedCancellation = { yield(); writes++ }
                    )
                }
            }
            assertEquals(if (phase == RootMountPhase.COMPLETED) 1 else 0, writes)
        }
    }

    @Test
    fun `published mount finishes migration before propagating cancellation`() = runBlocking {
        val events = mutableListOf<String>()
        assertFailsWith<CancellationException> {
            coroutineScope {
                val owner = this
                publishSavedMount {
                    events += "copy"
                    owner.cancel()
                    yield()
                    events += "row"
                    yield()
                    events += "migration"
                }
                events += "success"
            }
        }
        assertEquals(listOf("copy", "row", "migration"), events)
    }

    @Test
    fun `interrupted attribution publishes only a verified restoration`() = runBlocking {
        for (restored in listOf(true, false, null)) {
            var writes = 0
            val failure = CancellationException("interrupted")
            val caught = assertFailsWith<CancellationException> {
                withSavedMountRefreshOnFailure(
                    probe = { restored ?: error("Unavailable") },
                    update = { assertEquals(restored, it) },
                    onRestored = { yield(); writes++ }
                ) { throw failure }
            }
            assertTrue(caught === failure || caught.cause === failure)
            assertEquals(if (restored == true) 1 else 0, writes)
        }
    }

    @Test
    fun `a verified mount does not depend on a second indicator probe`() = runBlocking {
        assertTrue(savedMountActivated(
            execute = { progress ->
                progress(RootMountPhase.VERIFYING)
                progress(RootMountPhase.COMPLETED)
                RootMountResult.Success("mounted")
            },
            probe = { error("The verified mount must survive an unavailable indicator") }
        ))
    }

    @Test
    fun `cleanup only saved mount success does not activate the indicator`() = runBlocking {
        val cleanup = RootMountResult.Success("cleanup")
        assertFalse(savedMountActivated(execute = { cleanup }, probe = { false }))
        assertTrue(savedMountActivated(execute = { cleanup }, probe = { true }))
        assertFailsWith<CancellationException> {
            savedMountActivated(execute = { cleanup }, probe = { throw CancellationException() })
        }
        assertFailsWith<IllegalStateException> {
            savedMountActivated(execute = { cleanup }, probe = { error("unknown status") })
        }
        assertFailsWith<IllegalStateException> {
            savedMountActivated(execute = { RootMountResult.Busy(null) }, probe = { true })
        }
        Unit
    }

    @Test
    fun `saved installs retain unavailable bundles in the payload but not in applied patch rows`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val persist = detail.substringAfter("private suspend fun persistInstallMetadata(", "")
            .substringBefore("private suspend fun prepareReplacedInstalledVariant(")
        assertTrue(persist.substringBefore("val keepSavedHistory").contains("patchSelection = selection,"))
        assertTrue(persist.contains("val availableIds = patchBundleRepository.sources.first().map { it.uid }.toSet()"))
        assertTrue(persist.contains("val persistableSelection = selection.filterKeys { it in availableIds }"))
        val write = persist.substringAfter("val persistReplacement:", "").substringBefore("if (sourceInstallType")
        assertTrue(write.contains("patchSelection = persistableSelection,"))
        assertTrue(write.contains("selectionPayload = selectionPayload,"))
    }

    @Test
    fun `a retained uninstall uses the saved payload without the old custom installer`() {
        val uninstall = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
            .substringAfter("private suspend fun handleUninstallSuccess(", "")
            .substringBefore("private suspend fun executeSavedMount(")
        val update = uninstall.substringAfter("val updatedApp = withContext", "")
            .substringAfter("installedAppRepository.addOrUpdate(", "").substringAfter("currentApp.copy(", "")
            .substringBefore("installedApp = updatedApp")
        assertTrue(update.contains("installType = InstallType.SAVED"))
        assertTrue(update.contains("selectionPayload = payload"))
        assertTrue(update.contains("customInstallerPackageName = null"))
    }

    @Test
    fun `manual saved APK and history use the cancellation safe publication boundary`() {
        val manual = source("ui/viewmodel/PatcherViewModel.kt")
            .substringAfter("private suspend fun persistPatchedAppLocked(", "")
            .substringAfter("installedAppRepository.patchedAppFilesMutex.withLock {", "")
            .substringBefore("pendingHistoricalEntry?.discard()")
        val prepare = manual.indexOf("PendingPatchedAppReplacement.prepare(")
        val publish = manual.indexOf("PendingPatchedAppReplacement.commitPrepared(savedCopyReplacement) {")
        assertTrue(prepare >= 0 && publish > prepare, "manual writer bypasses cancellation protection")
        val body = manual.substring(publish).substringBefore("\n                }")
        assertTrue(body.contains("pendingHistoricalEntry.commitWith("))
        assertTrue(body.contains("persistReplacement()"))
        assertFalse(manual.contains("savedCopyReplacement?.rollback("))
    }

    @Test
    fun `migration cleans only the unreferenced source after the replacement commits`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val persist = detail.substringAfter("private suspend fun persistInstallMetadata(", "")
            .substringBefore("private suspend fun prepareReplacedInstalledVariant(")
        val commit = persist.indexOf("PendingPatchedAppReplacement.persistSavedInstall(")
        val retain = persist.indexOf("sourceEntryKey != preservedSavedEntryKey")
        val migrate = persist.indexOf("installedAppRepository.migrateAutoPatchTarget(")
        assertTrue(commit >= 0 && retain > commit && migrate > retain)
        assertTrue(persist.indexOf("installedAppRepository.deleteMigratedSavedEntry(app)") > migrate)
        val repository = source("domain/repository/InstalledAppRepository.kt")
        val cleanup = repository.substringAfter("internal suspend fun deleteMigratedSavedEntry(", "")
            .substringBefore("fun getAll()")
        val remove = cleanup.indexOf("delete(app)")
        val lock = cleanup.indexOf("patchedAppFilesMutex.withLock")
        val snapshot = cleanup.indexOf("getAll().first().any")
        assertTrue(remove >= 0 && lock > remove && snapshot > lock)
        assertTrue(cleanup.indexOf("if (!retained && source.isFile) source.delete()") > snapshot)
        val restore = repository.substringAfter("internal suspend fun restoreArchivedApp(", "")
            .substringBefore("suspend fun rememberVersionCode(")
        val packageLock = restore.indexOf("withSavedAppMutation(record.currentPackageName)")
        val fileLock = restore.indexOf("patchedAppFilesMutex.withLock")
        assertTrue(packageLock >= 0 && fileLock > packageLock && restore.indexOf("dao.get(key)") > fileLock)
    }

    @Test
    fun `direct mounting persists only the selected saved payload after activation`() {
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val payload = detail.substringAfter("private suspend fun mountSavedPayload(")
            .substringBefore("private suspend fun prepareSavedMountRequest(")
        val activated = payload.indexOf("val mounted = executeSavedMount(request)")
        val observed = payload.indexOf("recordMountState(mounted, request.packageName)")
        val guard = payload.indexOf("if (mounted && app.installType == InstallType.SAVED)")
        val persist = payload.indexOf(
            "persistInstallMetadata(InstallType.MOUNT, request.expectedVersionName, request.packageName)"
        )
        assertTrue(activated >= 0 && observed > activated && guard > observed && persist > guard)
        val prepare = detail.substringAfter("private suspend fun prepareSavedMountRequest(")
            .substringBefore("filesystem.findPatchedAppFile(packageName)")
        assertTrue(prepare.contains("check(app?.installType != InstallType.SAVED || saved != null)"))
    }

    @Test
    fun `saved mount callers check activation before reporting success`() {
        val saved = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val remount = saved.substringAfter("fun remountSavedInstallation()")
            .substringBefore("private suspend fun mountSavedPayload(")
        assertFalse(remount.substringBefore("try {").contains("isMounted = false"))
        val payload = saved.substringAfter("private suspend fun mountSavedPayload(")
            .substringBefore("private suspend fun stockApksForRootSwitch(")
        assertFalse(payload.contains("rootMountCoordinator.execute("))
        assertTrue(payload.contains("executeSavedMount("))
        val install = saved.substringAfter("is InstallerManager.InstallPlan.Mount -> {")
            .substringBefore("is InstallerManager.InstallPlan.RootPlayStore -> {")
        val activation = install.indexOf("executeSavedMount(prepared)")
        val verified = install.indexOf("check(mounted)")
        val persisted = install.indexOf("val persisted = tryPersistInstallMetadata(")
        assertTrue(activation >= 0 && activation < verified && verified < persisted)
        assertTrue(install.substringAfter("if (!persisted) return@withSavedAppMutation", "").contains("markInstallSuccess("))
        for (path in listOf(install, payload)) {
            val lock = path.indexOf("withSavedAppMutation(app.currentPackageName,")
            val check = path.indexOf("isCurrentSavedEntry(app)")
            assertTrue(lock >= 0 && lock < check && check < path.indexOf("executeSavedMount("))
        }
        val repair = saved.substringAfter("val restored = CacheCleanupGuard.withCacheInUse")
            .substringBefore("} finally {")
        assertTrue(repair.contains("mountSavedPayloadLocked(packageName, app)"))
        val confirmation = repair.substringAfter("rootRestoreDowngradeTarget = requireNotNull(restored.downgradeTarget)", "")
        assertTrue(confirmation.substringBefore("null ->").contains("return@withSavedAppMutation false"))
        assertTrue(confirmation.contains("if (!repaired) return@launch"))
        for (path in listOf(remount, saved.substringAfter("fun mountOrUnmount()").substringBefore("fun uninstall()"))) {
            val beforeToast = path.substringBefore("context.toast(context.getString(R.string.mounted))")
            assertTrue(beforeToast.contains("mountSavedPayload(pkgName, app)"))
            assertTrue(beforeToast.contains("if (!mounted)"))
            assertTrue(path.contains("throw cancelled"))
        }
    }

    @Test
    fun `patcher and saved installs pass mount eligibility`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val saved = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        // The fallback prompt only checks the installer's mode; the plan, with mount eligibility,
        // is resolved once the prompt is accepted.
        val fallbackAccept = patcher.substringAfter("fun confirmFallbackInstallPrompt()")
            .substringBefore("fun dismissFallbackInstallPrompt()")

        assertTrue(
            Regex(
                """allowMount\s*=\s*usingMountInstall\s*&&\s*""" +
                    """(expectedPackage|currentPackageInfo\.packageName)\s*==\s*packageName"""
            )
                .findAll(patcher)
                .count() >= 4
        )
        assertTrue(fallbackAccept.contains("allowMount = usingMountInstall && expectedPackage == packageName"))
        assertTrue(saved.contains("val allowMount = app.supportsRootMount(targetPackage)"))
        assertTrue(saved.contains("allowMount = allowMount"))
    }

    @Test
    fun `root recovery states never offer the fallback installer`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val patcherScreen = source("ui/screen/PatcherScreen.kt")
        val failureHandler = patcher.substringAfter("private suspend fun showInstallFailure(")
            .substringBefore("private fun showSignatureMismatchPrompt(")
        val rootMount = patcher.substringAfter("private suspend fun performRootMount(")
            .substringBefore("fun confirmRootDowngrade()")

        assertTrue(failureHandler.contains("val fallbackPrompt = if (allowFallback && target != null && lastToken != null)"))
        assertTrue(failureHandler.contains("buildFallbackPrompt(adjusted, target, lastToken, expectedPackage ?: packageName, useMount)"))
        assertTrue(rootMount.contains("is RootMountResult.Busy ->"))
        assertTrue(rootMount.contains("R.string.root_mount_recovery_in_progress"))
        assertTrue(rootMount.contains("result.reason ?: \"Persisted phase: \""))
        assertTrue(rootMount.contains("showRootMountRecovery("))
        assertTrue(rootMount.contains("allowFallback = false"))
        assertTrue(patcherScreen.contains("viewModel.rootMountRecoveryMessage?.let"))
        assertTrue(patcherScreen.contains("R.string.root_mount_recovered_title"))
    }

    @Test
    fun `post patch installer pickers allow only compatible root mount mode overrides`() {
        val patcher = source("ui/viewmodel/PatcherViewModel.kt")
        val patcherScreen = source("ui/screen/PatcherScreen.kt")
        val batchActions = source("ui/screen/BatchResultActions.kt")
        val batchViewModel = source("ui/viewmodel/BatchPatcherViewModel.kt")
        val batchCoordinator = source("domain/batch/BatchPatchCoordinator.kt")
        val batchModels = source("domain/batch/BatchPatchModels.kt")
        val installerManager = source("domain/installer/InstallerManager.kt")
        val rootInstaller = source("domain/installer/RootInstaller.kt")
        val rootPlayStoreInstall = source("domain/installer/root/RootPlayStoreInstall.kt")
        val rootExternalInstallRecovery = source(
            "domain/installer/root/RootExternalInstallRecovery.kt"
        )
        val installerPicker = source("ui/component/patcher/InstallPickerDialog.kt")
        val installerConfiguration = source(
            "ui/component/patcher/ShizukuConfigurationDialog.kt"
        )
        val patchAvailability = source("patcher/patch/PatchAvailability.kt")
        val filesystem = source("data/platform/Filesystem.kt")
        val appInfoScreen = source("ui/screen/InstalledAppInfoScreen.kt")
        val dashboard = source("ui/screen/DashboardScreen.kt")
        val patcherSignerCheck = patcher
            .substringAfter("private suspend fun installedSignerMatchesStockSource(")
            .substringBefore("private suspend fun canSelectRootMountForPatchedOutput(")
        val batchSignerCheck = batchCoordinator
            .substringAfter("private suspend fun installedSignerMatchesStockSource(")
            .substringBefore("private suspend fun patchSelectionSupportsRootMountModeOverride(")
        val selectedInstall = patcher
            .substringAfter("fun installWithSelectedToken(")
            .substringBefore("private fun installWithTokenInternal(")
        val batchPersistence = batchCoordinator
            .substringAfter("private suspend fun persistResult(")
            .substringBefore("private suspend fun prunePersistedBatchOutputs(")

        assertTrue(
            patcherSignerCheck.indexOf("val stockArchive") <
                patcherSignerCheck.indexOf("if (installedInfo == null) return true")
        )
        assertTrue(
            batchSignerCheck.indexOf("val stockArchive") <
                batchSignerCheck.indexOf("if (installedInfo == null) return true")
        )
        assertTrue(patcherScreen.contains("val supportsRootMount = viewModel.supportsRootMount"))
        assertTrue(patcherScreen.contains("val mountModeSupportsRootMount = viewModel.usingMountInstall && supportsRootMount"))
        assertTrue(patcherScreen.contains("LaunchedEffect(mountModeSupportsRootMount)"))
        assertFalse(patcherScreen.contains("patchAvailabilityEnabled"))
        assertTrue(patcherScreen.contains("viewModel.isInstallerTokenSelectable(entry.token)"))
        assertTrue(patcherScreen.contains("entry.token == InstallerManager.Token.AutoSaved && !supportsRootMount"))
        assertTrue(patcherScreen.contains("onConfirm = viewModel::installWithSelectedToken"))
        assertTrue(patcher.contains("private suspend fun patchSelectionSupportsRootMountModeOverride("))
        assertTrue(patcher.contains("if (completedPatchHadFailures) return false"))
        assertTrue(patcher.contains("appliedSelection.isCompatibleWithInstallerRules("))
        assertTrue(patcher.contains("completedPatchHadFailures = failedPatchIndexes.isNotEmpty()"))
        assertTrue(patchAvailability.contains("fun PatchSelection.isCompatibleWithInstallerRules("))
        assertTrue(patchAvailability.contains("return adjusted == current"))
        assertTrue(patcher.contains("private fun verifiedStandaloneStockCandidates("))
        assertTrue(patcher.contains("fs.findOriginalAppFiles("))
        assertTrue(filesystem.contains("fun findOriginalAppFiles("))
        assertTrue(filesystem.contains("findOriginalAppFiles(packageName, version, versionCode).firstOrNull()"))
        assertTrue(patcher.contains("pm.getPackageInfo(candidate, includeSigning = true)"))
        assertTrue(patcher.contains("pm.getSignature(info) != null"))
        assertTrue(patcher.contains("private suspend fun canSelectRootMountForPatchedOutput("))
        assertTrue(patcher.contains("pm.getPackageInfo(outputFile, includeSigning = true)"))
        assertTrue(patcher.contains("fs.isManagedPatchedAppFile(candidate)"))
        assertTrue(patcher.contains("info.sharedUserId == null"))
        assertTrue(patcher.contains("packageInfoIsCompleteSingleApk(info)"))
        assertTrue(patcher.contains("private suspend fun installedSignerMatchesStockSource("))
        assertTrue(patcher.contains("pm.getSignature(installedInfo.packageName).toByteArray()"))
        assertTrue(patcher.contains("val stockSource = stockCandidates.firstOrNull"))
        assertTrue(patcher.contains("installedSignerMatchesStockSource(installedInfo, it)"))
        assertTrue(patcher.contains("private fun installedPackageMatchesSourceVersion("))
        assertTrue(patcher.contains("pm.getVersionCode(installed) == sourceVersionCode"))
        assertTrue(patcher.contains("rootMountStockIdentityUsable("))
        assertTrue(patcher.contains("private suspend fun verifiedSplitStockSource("))
        assertTrue(patcher.contains("SplitApkPreparer.extractEntriesForProcessing(candidate, workspace)"))
        assertTrue(patcher.contains("verifiedStockSet(extracted.map(packageStateReader::inspect))"))
        assertTrue(patcher.contains("hasStockSource = stockCandidates.isNotEmpty() || hasSplitStockSource"))
        assertTrue(patcher.contains("stockIdentityCompatible = stockSource != null || splitStockIdentityCompatible"))
        assertTrue(patcher.contains("patchedArtifact.splitName == null && patchedArtifact.topology == \"SINGLE\""))
        assertTrue(patcher.contains("patchedArtifact.splitName == null && patchedArtifact.topology == \"SPLIT\""))
        assertTrue(patcher.contains("patchedHasSigningCertificate = !patchedArtifact.signerSha256.isNullOrBlank()"))
        assertTrue(patcher.contains("installedHasSharedUserId = installedInfo?.sharedUserId != null"))
        assertTrue(patcher.contains("hasUsableStockIdentity = hasUsableStockIdentity"))
        assertTrue(patcher.contains("hasUsableSplitStockIdentity = hasUsableSplitStockIdentity"))
        assertTrue(patcher.contains("patchedVersionMatchesSource = patched.versionName == sourceVersionName"))
        assertTrue(patcher.contains("supportsRootMount = patchedPackageInfo?.packageName == packageName"))
        assertTrue(patcher.contains("stockNeedsReplacement -> {"))
        assertTrue(patcher.contains("val stock = verifiedStandaloneStockCandidates("))
        assertTrue(patcher.contains("installedSignerMatchesStockSource(installedBaseInfo, candidate)"))
        assertTrue(patcher.contains("private fun refreshRootMountModeOverrideAsync()"))
        assertTrue(patcher.contains("rootMountModeOverrideRefreshJob?.cancel()"))
        assertTrue(patcher.contains("rootMountModeOverrideRefreshJob = viewModelScope.launch(Dispatchers.IO)"))
        assertTrue(patcher.contains("withContext(Dispatchers.Main)"))
        assertTrue(patcher.contains("refreshRootMountModeOverrideAsync()"))
        assertTrue(patcher.contains("allowModeOverride = false"))
        assertTrue(patcher.contains("fun installWithSelectedToken(token: InstallerManager.Token)"))
        assertTrue(selectedInstall.contains("if (!crossModeMountRequested)"))
        assertFalse(selectedInstall.contains("getBlocking()"))
        assertTrue(selectedInstall.contains("withContext(Dispatchers.IO)"))
        assertTrue(selectedInstall.contains("canSelectRootMountForPatchedOutput()"))
        assertTrue(patcher.contains("allowModeOverride = true"))
        assertTrue(
            patcher.contains(
                "installerManager.baseInstallerToken(token) == InstallerManager.Token.AutoSaved"
            )
        )
        assertTrue(patcher.contains("allowMount = requestedMount && expectedPackage == packageName"))
        assertTrue(batchActions.contains("installerTokenSelectableForPatchedOutput("))
        assertTrue(batchActions.contains("withContext(Dispatchers.IO)"))
        assertFalse(batchActions.contains("patchAvailabilityEnabled"))
        assertTrue(batchActions.contains("viewModel.supportsRootMountPackage(requestedItem.key)"))
        assertTrue(batchActions.contains("viewModel.supportsRootMount(requestedItem.key)"))
        assertTrue(batchActions.contains("val requestedItemKey = Triple("))
        assertTrue(batchActions.contains("if (currentInstallerPickerItemKey != requestedItemKey) return false"))
        assertTrue(batchActions.contains("installerPickerSupportsRootMount = supportsRootMount"))
        assertTrue(batchActions.contains("installerPickerSupportsRootMountPackage = supportsRootMountPackage"))
        assertTrue(batchActions.contains("installerPickerEligibilityItemKey = requestedItemKey"))
        assertTrue(batchActions.contains("LaunchedEffect(showInstallerPicker, currentInstallerPickerItemKey)"))
        assertTrue(batchActions.contains("refreshInstallerPickerEligibility(currentItem)"))
        assertTrue(batchActions.contains("!requestedItem.useMount &&"))
        assertTrue(batchActions.contains("supportsRootMount = installerPickerSupportsRootMount"))
        assertTrue(batchActions.contains("!installerPickerSupportsRootMountPackage"))
        assertTrue(batchViewModel.contains("suspend fun supportsRootMount(key: String)"))
        assertTrue(batchViewModel.contains("coordinator.supportsRootMountModeOverride(key)"))
        assertTrue(batchViewModel.contains("fun supportsRootMountPackage(key: String)"))
        assertTrue(batchCoordinator.contains("private suspend fun patchSelectionSupportsRootMountModeOverride("))
        assertTrue(batchCoordinator.contains("if (item.hadPatchFailures) return false"))
        assertTrue(batchCoordinator.contains("item.selection.isCompatibleWithInstallerRules("))
        assertTrue(batchCoordinator.contains("hadPatchFailures = patchResult.hadPatchFailures"))
        assertTrue(batchCoordinator.contains("hadPatchFailures = info.outputData"))
        assertTrue(batchPersistence.contains("bundles = item.bundles,"))
        assertTrue(
            batchPersistence.indexOf("bundles = item.bundles,") <
                batchPersistence.indexOf("bundle.copy(patchNames = emptySet())")
        )
        assertTrue(batchPersistence.contains("item.copy(logLines = emptyList())"))
        assertTrue(batchModels.contains("val hadPatchFailures: Boolean = false"))
        assertTrue(batchModels.contains("val hadPatchFailures: Boolean = true"))
        assertTrue(batchCoordinator.contains("private fun verifiedStandaloneStockCandidates("))
        assertTrue(batchCoordinator.contains("fs.findOriginalAppFiles("))
        assertTrue(batchCoordinator.contains("val localSource = (item.input as? SelectedApp.Local)?.file"))
        assertTrue(batchCoordinator.contains("pm.getPackageInfo(candidate, includeSigning = true)"))
        assertTrue(batchCoordinator.contains("pm.getSignature(info) != null"))
        assertTrue(batchCoordinator.contains("pm.getPackageInfo(patchedFile, includeSigning = true)"))
        assertTrue(batchCoordinator.contains("fs.isManagedPatchedAppFile(candidate)"))
        assertTrue(batchCoordinator.contains("info.sharedUserId == null"))
        assertTrue(batchCoordinator.contains("packageInfoIsCompleteSingleApk(info)"))
        assertTrue(batchCoordinator.contains("private suspend fun installedSignerMatchesStockSource("))
        assertTrue(batchCoordinator.contains("pm.getSignature(installedInfo.packageName).toByteArray()"))
        assertTrue(batchCoordinator.contains("val stockSource = stockCandidates.firstOrNull"))
        assertTrue(batchCoordinator.contains("installedSignerMatchesStockSource(installedInfo, it)"))
        assertTrue(batchCoordinator.contains("private fun installedPackageMatchesSourceVersion("))
        assertTrue(batchCoordinator.contains("pm.getVersionCode(installed) == sourceVersionCode"))
        assertTrue(batchCoordinator.contains("rootMountStockIdentityUsable("))
        assertTrue(batchCoordinator.contains("private suspend fun verifiedSplitStockSource("))
        assertTrue(batchCoordinator.contains("SplitApkPreparer.extractEntriesForProcessing(candidate, workspace)"))
        assertTrue(batchCoordinator.contains("verifiedStockSet(extracted.map(packageStateReader::inspect))"))
        assertTrue(batchCoordinator.contains("hasStockSource = stockCandidates.isNotEmpty() || hasSplitStockSource"))
        assertTrue(batchCoordinator.contains("stockIdentityCompatible = stockSource != null || splitStockIdentityCompatible"))
        assertTrue(batchCoordinator.contains("suspend fun supportsRootMountModeOverride(key: String)"))
        assertTrue(batchCoordinator.contains("patchedArtifact.splitName == null && patchedArtifact.topology == \"SINGLE\""))
        assertTrue(batchCoordinator.contains("patchedArtifact.splitName == null && patchedArtifact.topology == \"SPLIT\""))
        assertTrue(batchCoordinator.contains("patchedHasSigningCertificate = !patchedArtifact.signerSha256.isNullOrBlank()"))
        assertTrue(batchCoordinator.contains("installedHasSharedUserId = installedInfo?.sharedUserId != null"))
        assertTrue(batchCoordinator.contains("hasUsableStockIdentity = hasUsableStockIdentity"))
        assertTrue(batchCoordinator.contains("hasUsableSplitStockIdentity = hasUsableSplitStockIdentity"))
        assertTrue(installerManager.contains("com.android.vending.splits.required"))
        assertTrue(installerManager.contains("packageInfo.splitNames.isNullOrEmpty()"))
        assertTrue(installerManager.contains("packageInfo.applicationInfo?.splitSourceDirs.isNullOrEmpty()"))
        assertTrue(installerManager.contains("InstallPlan.Mount(target, installAsPlayStore = true)"))
        assertFalse(rootInstaller.contains("pm set-installer"))
        assertTrue(rootInstaller.contains("stageInstalledBaseApk"))
        assertTrue(rootInstaller.contains("installAsPlayStore"))
        assertTrue(rootPlayStoreInstall.contains("reinstallMountedStockAsPlayStore"))
        assertTrue(rootPlayStoreInstall.contains("restoreMountAfterPackageChange = true"))
        assertTrue(rootExternalInstallRecovery.contains("record.restoreMountAfterPackageChange"))
        assertTrue(installerPicker.contains("PlayStoreSourceConfigurationDialog("))
        assertFalse(installerPicker.contains("val showPlayStoreToggle"))
        assertTrue(installerConfiguration.contains("fun PlayStoreSourceConfigurationDialog("))
        assertFalse(batchCoordinator.contains("R.string.mount_split_not_supported"))
        assertTrue(batchCoordinator.contains("R.string.root_mount_incompatible_output"))
        assertTrue(batchCoordinator.contains("val crossModeMountRequested = installerToken != null && !item.useMount && requestedMount"))
        assertFalse(batchCoordinator.contains("val crossModeMountAllowed ="))
        assertTrue(batchCoordinator.contains("supportsRootMountModeOverride = crossModeMountRequested &&"))
        assertTrue(batchCoordinator.contains("if (crossModeMountRequested && !supportsRootMountModeOverride)"))
        assertTrue(batchCoordinator.contains("verifiedStandaloneStockCandidates(item, targetPackage)"))
        assertTrue(batchCoordinator.contains("installedSignerMatchesStockSource(installedInfo, candidate)"))
        assertTrue(batchCoordinator.contains("allowMount = requestedMount && supportsRootMount"))
        assertTrue(appInfoScreen.contains("!viewModel.supportsRootMount"))
        assertTrue(dashboard.contains("!quickActionViewModel.supportsRootMount"))
    }

    @Test
    fun `saved rooted mount deletion removes the root module first`() {
        val list = source("ui/viewmodel/InstalledAppsViewModel.kt")
        val detail = source("ui/viewmodel/InstalledAppInfoViewModel.kt")
        val screen = source("ui/screen/InstalledAppInfoScreen.kt")

        assertTrue(list.contains("removeModuleAfterUnmount = true"))
        assertTrue(detail.contains("removeModuleAfterUnmount = true"))
        assertTrue(list.indexOf("removeRootMountModule(app)") < list.indexOf("installedAppsRepository.delete(app)"))
        assertTrue(list.contains("if (clearSavedData(installedApp, deleteRecord = true))"))
        assertTrue(list.contains("toDelete.forEach { app ->"))
        assertTrue(list.contains("if (deleteAppEntry(app))"))
        assertTrue(list.contains("withSavedAppMutation(app.currentPackageName) { deleteAppEntryLocked(app) }"))
        assertTrue(detail.contains("withSavedAppMutation(app.currentPackageName) { clearSavedDataLocked(app, deleteRecord) }"))
        val patcher = source("ui/viewmodel/PatcherViewModel.kt").substringAfter("private suspend fun performRootMount(")
            .substringBefore("fun confirmRootDowngrade()")
        val lock = patcher.indexOf("withSavedAppMutation(packageInfo.packageName)")
        val activate = patcher.indexOf("rootMountCoordinator.execute(")
        assertTrue(lock >= 0 && lock < activate && activate < patcher.indexOf("persistPatchedAppLocked("))
        val detailDelete = detail.substringAfter("private suspend fun clearSavedData(")
            .substringBefore("private suspend fun removeRootMountModule(")
        assertTrue(
            detailDelete.indexOf("removeRootMountModule(app)") <
                detailDelete.indexOf("installedAppRepository.delete(app)")
        )
        assertTrue(detail.contains("val deletingSavedRootApp = app.installType == InstallType.MOUNT"))
        assertTrue(detail.contains("isDeletingSavedRootApp = true"))
        assertTrue(screen.contains("delete_root_mount_saved_app_description"))
        assertTrue(screen.contains("if (viewModel.isDeletingSavedRootApp)"))
        assertTrue(screen.contains("delete_root_mount_saved_app_progress"))
    }

    @Test
    fun `bulk delete warns about root modules before confirming the displayed selection`() {
        val dialog = source("ui/screen/DashboardScreen.kt")
            .substringAfter("if (showDeleteSavedAppsDialog)")
            .substringBefore("if (showDeleteConfirmationDialog)")
        assertTrue(dialog.contains("selection.rootMountCount"), "Check the actual delete selection")
        assertTrue(dialog.contains("if (rootMountCount > 0)"))
        assertTrue(dialog.contains("R.plurals.selected_root_mount_delete_warning"))
        assertTrue(dialog.contains("R.plurals.selected_apps_delete_dialog_description_quantity"))
        assertTrue(dialog.substringAfter("onConfirm =").contains("deleteSelectedApps(selection)"))
    }

    private fun source(relativePath: String): String = sequenceOf(
        File("app/src/main/java/app/universal/patch/manager/$relativePath"),
        File("src/main/java/app/universal/patch/manager/$relativePath")
    ).first { it.isFile }.readText()
}
