package app.universal.patch.manager.network.runtime

const val INTERNAL_RUNTIME_SUPPORT_PACKAGE = "app.universal.patch.manager.support.runtime"

/** Identify support even when its APK is missing, failed, or awaiting trust. */
val PatcherRuntimePluginSourceEntry.isInternalSupport: Boolean
    get() = catalogId == PatcherRuntimeKind.SHARED_SUPPORT.id ||
        expectedKind == PatcherRuntimeKind.SHARED_SUPPORT.id ||
        expectedPackageName == INTERNAL_RUNTIME_SUPPORT_PACKAGE ||
        assetSelector.removeSuffix(".apk").equals("shared-support-plugin", ignoreCase = true)

val PatcherRuntimePluginSourceState.isInternalSupport: Boolean
    get() = entry.isInternalSupport ||
        (state as? PatcherRuntimePluginSourceState.State.Loaded)?.plugin?.kind == PatcherRuntimeKind.SHARED_SUPPORT ||
        (state as? PatcherRuntimePluginSourceState.State.Untrusted)?.packageName == INTERNAL_RUNTIME_SUPPORT_PACKAGE

/** Use the catalog dependency when available. An untrusted URL import cannot replace it. */
internal fun Collection<PatcherRuntimePluginSourceState>.preferredSharedSupportSource(): PatcherRuntimePluginSourceState? {
    val sources = filter { it.isInternalSupport }
    return sources.firstOrNull { it.entry.catalogId != null }
        ?: sources.firstOrNull { it.entry.trustedSignatureHex != null }
}

fun isInternalRuntimePlugin(packageName: String, state: PatcherRuntimePluginState?): Boolean =
    packageName == INTERNAL_RUNTIME_SUPPORT_PACKAGE ||
        (state as? PatcherRuntimePluginState.Loaded)?.plugin?.kind == PatcherRuntimeKind.SHARED_SUPPORT
