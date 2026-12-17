package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class BundleUpdateNetworkPolicyTest {
    @Test fun offlineIsBlockedRegardlessOfDownloadPermissions() {
        for (unmetered in listOf(false, true))
            for (allowMetered in listOf(false, true))
                for (allowUnsafe in listOf(false, true))
                    assertEquals(BundleUpdateNetworkBlock.OFFLINE,
                        bundleUpdateNetworkBlock(false, unmetered, allowMetered, allowUnsafe))
    }

    @Test fun privateUpdateBadgesExpireWithTheirCredentialButPublicBadgesSurvive() {
        val public = PatchBundleRepository.ManualBundleUpdateInfo("v2", null, "2")
        val first = PatchBundleRepository.ManualBundleUpdateInfo("v2", null, "2", "first")
        val second = PatchBundleRepository.ManualBundleUpdateInfo("v2", null, "2", "second")
        val badges = listOf(public, first, second)
        assertEquals(listOf(public, first), badges.filter { it.visibleFor("first") })
        assertEquals(listOf(public, second), badges.filter { it.visibleFor("second") })
        assertEquals(listOf(public), badges.filter { it.visibleFor(null) })
    }

    @Test fun meteredNetworkRequiresPermission() {
        assertEquals(BundleUpdateNetworkBlock.METERED,
            bundleUpdateNetworkBlock(true, false, false))
        assertNull(bundleUpdateNetworkBlock(true, false, true))
        assertNull(bundleUpdateNetworkBlock(true, false, false, allowUnsafe = true))
    }

    @Test fun onlyForegroundVersionChecksCanUseRestrictedMobileData() {
        val metered = BundleUpdateNetworkBlock.METERED
        val offline = BundleUpdateNetworkBlock.OFFLINE
        assertNull(bundleVersionCheckBlock(metered, userInitiated = true))
        assertEquals(metered, bundleVersionCheckBlock(metered, userInitiated = false))
        assertEquals(offline, bundleVersionCheckBlock(offline, userInitiated = true))
        assertEquals(offline, bundleVersionCheckBlock(offline, userInitiated = false))
    }

    @Test fun meteredDownloadRequiresConsentForOnlyTheOutdatedSelections() = kotlinx.coroutines.runBlocking {
        val checked = mutableListOf<Int>()
        val result = planManualBundleDownload(listOf(1, 2), false, BundleUpdateNetworkBlock.METERED) {
            checked += it
            it == 2
        }
        assertEquals(listOf(1, 2), checked)
        assertEquals(ManualBundleDownload.Confirm(listOf(2)), result)
        assertEquals(ManualBundleDownload.UpToDate,
            planManualBundleDownload(listOf(1), false, BundleUpdateNetworkBlock.METERED) { false })
    }

    @Test fun meteredUpToDateCheckClearsOnlyTheWithdrawnBadge() = kotlinx.coroutines.runBlocking {
        val withdrawn = Any()
        val other = Any()
        val badges = MutableStateFlow(mapOf(1 to withdrawn, 2 to other))
        val result = planManualBundleDownload(listOf(1), false, BundleUpdateNetworkBlock.METERED) { uid ->
            badges.clearWithdrawnBundleBadge(uid, withdrawn, "stable", "stable", pinned = false)
            false
        }
        assertEquals(ManualBundleDownload.UpToDate, result)
        assertEquals(mapOf(2 to other), badges.value)
    }

    @Test fun meteredCheckKeepsPinnedReselectedAndNewerBadges() = kotlinx.coroutines.runBlocking {
        val observed = PatchBundleRepository.ManualBundleUpdateInfo("v2", null, "2")
        val badges = MutableStateFlow(mapOf(1 to observed))
        badges.clearWithdrawnBundleBadge(1, observed, "stable", "stable", pinned = true)
        assertSame(observed, badges.value[1])
        badges.clearWithdrawnBundleBadge(1, observed, "stable", "preview", pinned = false)
        assertSame(observed, badges.value[1])
        val newer = PatchBundleRepository.ManualBundleUpdateInfo("v3", null, "3")
        badges.value = mapOf(1 to newer)
        badges.clearWithdrawnBundleBadge(1, observed, "stable", "stable", pinned = false)
        assertSame(newer, badges.value[1])
    }

    @Test fun meteredCheckKeepsAnIdenticalBadgeReconfirmedDuringLookup() = kotlinx.coroutines.runBlocking {
        fun availableUpdate() = PatchBundleRepository.ManualBundleUpdateInfo("v2", null, "2")
        val badges = MutableStateFlow(mapOf(1 to availableUpdate(), 2 to availableUpdate()))
        val observed = badges.value
        val refreshed = availableUpdate()
        badges.value = observed + (1 to refreshed)

        // Both delayed checks report the installed v1. Only source 1 reconfirmed v2.
        for ((uid, badge) in observed) {
            badges.clearWithdrawnBundleBadge(uid, badge, "stable", "stable", pinned = false)
        }
        assertSame(refreshed, badges.value[1])
        assertFalse(2 in badges.value)
    }

    @Test fun cancelledMeteredCheckCannotClearABadgeAfterWaitingForUpdates() = kotlinx.coroutines.runBlocking {
        val observed = Any()
        val badges = MutableStateFlow(mapOf(1 to observed))
        launch {
            cancel()
            badges.clearWithdrawnBundleBadge(1, observed, "stable", "stable", pinned = false)
        }.join()
        assertSame(observed, badges.value[1])
    }

    @Test fun failedVersionCheckCannotBlockHealthySelectionsOrAuthorizeAnUncheckedPayload() = kotlinx.coroutines.runBlocking {
        val failure = java.io.IOException("manifest unavailable")
        suspend fun needsDownload(id: Int): Boolean = if (id == 1) throw failure else id == 2
        val metered = BundleUpdateNetworkBlock.METERED
        assertEquals(ManualBundleDownload.Confirm(listOf(2), listOf(1)),
            planManualBundleDownload(listOf(1, 2, 3), false, metered, ::needsDownload))
        assertSame(failure, runCatching {
            planManualBundleDownload(listOf(1, 3), false, metered, ::needsDownload)
        }.exceptionOrNull())
        val cancelled = kotlinx.coroutines.CancellationException("new selection")
        assertSame(cancelled, runCatching {
            planManualBundleDownload(listOf(2, 1), false, metered) { if (it == 1) throw cancelled else true }
        }.exceptionOrNull())
    }

    @Test fun forcedDownloadStillNeedsConsentAndOfflineRequestsNeverCheckVersions() = kotlinx.coroutines.runBlocking {
        val targets = listOf(5)
        assertEquals(ManualBundleDownload.Confirm(targets),
            planManualBundleDownload(targets, true, BundleUpdateNetworkBlock.METERED) { error("forced") })
        assertEquals(ManualBundleDownload.Offline,
            planManualBundleDownload(targets, false, BundleUpdateNetworkBlock.OFFLINE) { error("offline") })
        assertEquals(ManualBundleDownload.Download(targets),
            planManualBundleDownload(targets, false, null) { error("normal download checks its version") })
    }

    @Test fun firstForcedDownloadFollowsOnlyTheSelectedDiscoveryMigration() {
        val legacy = "https://${ExternalBundlesEndpoints.STABLE_HOST}/bundles/id?id=8"
        val migrated = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(legacy)),
            sourceUrl = "https://github.com/example/patches", isPrerelease = false)).endpoint
        val request = SelectedBundleDownloads(mapOf(42 to legacy))
        assertTrue(request.matches(42, legacy))
        assertFalse(request.matches(42, migrated))
        request.migrated(43, legacy, migrated) // Another source resolved to the very same repository.
        assertFalse(request.matches(43, migrated))
        request.migrated(42, "different endpoint", migrated)
        assertFalse(request.matches(42, migrated))
        var badge = true
        reconcileDiscoverySelection(42, legacy, legacy, migrated, true, request::migrated) { badge = false }
        assertFalse(badge)
        assertTrue(request.matches(42, migrated))
        assertFalse(request.matches(42, legacy))
        assertFalse(request.matches(42, migrated.replace("stable", "prerelease")))
    }

    @Test fun firstForcedDownloadFollowsOnlyTheHydratedRegistryImport() {
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
            ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/example/patches", false))
        val jsonKey = "$endpoint|channel=RELEASE|pin=false|null|null"
        val request = SelectedBundleDownloads(mapOf(42 to jsonKey))
        fun hydrate(uid: Int, oldKey: String) = reconcileDiscoverySelection(
            uid, endpoint, oldKey, endpoint, legacyMigration = false, onMigration = request::migrated,
        ) { fail("Hydration changed the selected release") }

        hydrate(43, jsonKey)
        assertFalse(request.matches(43, endpoint))
        hydrate(42, jsonKey.replace("RELEASE", "LATEST"))
        assertFalse(request.matches(42, endpoint))
        assertTrue(request.matches(42, jsonKey))
        hydrate(42, jsonKey)
        assertTrue(request.matches(42, endpoint))
        assertFalse(request.matches(42, jsonKey))
        assertFalse(request.matches(42, endpoint.replace("stable", "prerelease")))
    }

    @Test fun queuedSelectionsFollowOnlyMatchingCommitsWhileActive() = kotlinx.coroutines.runBlocking {
        val pending = PendingBundleDownloads()
        val endpoint = "https://registry.example/bundle?channel=stable"
        val old = "legacy|channel=RELEASE|pin=false"
        val jsonKey = "$endpoint|channel=RELEASE|pin=false"
        val resume = CompletableDeferred<Unit>()
        val migration = launch(start = CoroutineStart.UNDISPATCHED) {
            resume.await()
            reconcileDiscoverySelection(42, "legacy", old, endpoint, true, pending::migrated) {}
            reconcileDiscoverySelection(43, endpoint, jsonKey, endpoint, false, pending::migrated) {}
        }
        lateinit var cancelled: SelectedBundleDownloads
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            pending.track(mapOf(42 to old)) { cancelled = it; resume.await() }
        }
        waiter.cancelAndJoin()
        pending.track(mapOf(42 to old, 43 to jsonKey, 44 to old)) { queued ->
            pending.track(mapOf(42 to old.replace("false", "true"), 43 to jsonKey.replace("RELEASE", "LATEST"))) { stale ->
                resume.complete(Unit)
                migration.join()
                assertTrue(queued.matches(42, endpoint))
                assertTrue(queued.matches(43, endpoint))
                assertFalse(queued.matches(44, endpoint))
                assertFalse(queued.matches(42, endpoint.replace("stable", "prerelease")))
                assertFalse(stale.matches(42, endpoint))
                assertFalse(stale.matches(43, endpoint))
                assertFalse(cancelled.matches(42, endpoint))
            }
        }
        pending.track(mapOf(42 to old)) { assertFalse(it.matches(42, endpoint)) }
    }

    @Test fun iconlessRegistryRefreshKeepsBadgeUntilTheDownloadOutcomeIsKnown() {
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
            ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/example/patches", false))
        var badge = true
        // The automatic attempt and the subsequent manual check can both retry icon hydration.
        repeat(2) {
            reconcileDiscoverySelection(42, endpoint, endpoint, endpoint, false, null) { badge = false }
        }
        assertTrue(badge)
        val request = SelectedBundleDownloads(mapOf(42 to endpoint))
        val other = endpoint.replace("stable", "prerelease")
        reconcileDiscoverySelection(42, endpoint, endpoint, other, false, request::migrated) { badge = false }
        assertFalse(badge)
        assertFalse(request.matches(42, other))
    }

    @Test fun unmeteredConnectionNeedsNoOverride() {
        assertNull(bundleUpdateNetworkBlock(true, true, false))
    }
}
