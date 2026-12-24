package app.universal.patch.manager.network.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class InternalRuntimeSupportTest {
    private fun entry() = PatcherRuntimePluginSourceEntry(
        "source", "https://github.com/example/runtimes", "unknown"
    )

    @Test fun supportIsIdentifiableWithoutALoadedApk() {
        val markers = listOf(
            entry().copy(catalogId = "shared-support"),
            entry().copy(expectedKind = "shared-support"),
            entry().copy(expectedPackageName = INTERNAL_RUNTIME_SUPPORT_PACKAGE),
            entry().copy(assetSelector = "shared-support-plugin")
        )
        markers.forEach { support ->
            assertTrue(support.isInternalSupport)
            listOf(
                PatcherRuntimePluginSourceState.State.Missing,
                PatcherRuntimePluginSourceState.State.Failed(IllegalStateException("broken")),
                PatcherRuntimePluginSourceState.State.Untrusted(INTERNAL_RUNTIME_SUPPORT_PACKAGE, "signer")
            ).forEach { state ->
                assertTrue(PatcherRuntimePluginSourceState(support, "support", null, support.repoUrl, state).isInternalSupport)
            }
        }
        assertFalse(entry().copy(catalogId = "morphe", expectedKind = "morphe").isInternalSupport)
    }

    @Test fun loadedAndInstalledSupportAreIdentifiableRegardlessOfDisplayName() {
        val plugin = LoadedPatcherRuntimePlugin(
            INTERNAL_RUNTIME_SUPPORT_PACKAGE, "custom name", "1.0.0",
            PatcherRuntimeKind.SHARED_SUPPORT, "source", File("support.apk")
        )
        val source = PatcherRuntimePluginSourceState(
            entry(), plugin.name, plugin.version, entry().repoUrl,
            PatcherRuntimePluginSourceState.State.Loaded(plugin)
        )
        assertTrue(source.isInternalSupport)
        assertTrue(isInternalRuntimePlugin(INTERNAL_RUNTIME_SUPPORT_PACKAGE, PatcherRuntimePluginState.Untrusted))
        assertTrue(isInternalRuntimePlugin(INTERNAL_RUNTIME_SUPPORT_PACKAGE, PatcherRuntimePluginState.Failed(Exception())))
        assertTrue(isInternalRuntimePlugin("alternate.package", PatcherRuntimePluginState.Loaded(plugin)))
        assertFalse(isInternalRuntimePlugin("morphe.package", PatcherRuntimePluginState.Loaded(plugin.copy(kind = PatcherRuntimeKind.MORPHE))))
    }

    @Test fun managedSupportTakesPrecedenceOverLegacyAndUntrustedSources() {
        val urlEntry = entry().copy(id = "url", assetSelector = "shared-support-plugin")
        val untrusted = PatcherRuntimePluginSourceState(
            urlEntry, "Shared support", null, urlEntry.repoUrl,
            PatcherRuntimePluginSourceState.State.Untrusted(INTERNAL_RUNTIME_SUPPORT_PACKAGE, "signer")
        )
        val legacy = untrusted.copy(
            entry = urlEntry.copy(id = "legacy", trustedSignatureHex = "signer"),
            state = PatcherRuntimePluginSourceState.State.Missing
        )
        val managed = legacy.copy(entry = legacy.entry.copy(id = "managed", catalogId = "shared-support"))

        assertNull(listOf(untrusted).preferredSharedSupportSource())
        assertEquals(legacy, listOf(untrusted, legacy).preferredSharedSupportSource())
        assertEquals(managed, listOf(untrusted, legacy, managed).preferredSharedSupportSource())
    }

    @Test fun supportUpdatePreferencesSurviveBackupRestore() {
        val local = entry().copy(catalogId = "shared-support", latest = true, trustedSignatureHex = "local-signer")
        val imported = local.copy(
            id = "backup",
            autoUpdate = false,
            latest = false,
            prerelease = true,
            versionKey = "shared-support-v1.0.0:hash",
            trustedSignatureHex = null
        )

        val restored = rebindImportedRuntimeSources(listOf(imported), listOf(local)).single()

        assertEquals(imported.copy(id = local.id), restored)
        assertEquals("shared-support-v1.0.0", importedRuntimeReleaseTag(restored))
    }
}
