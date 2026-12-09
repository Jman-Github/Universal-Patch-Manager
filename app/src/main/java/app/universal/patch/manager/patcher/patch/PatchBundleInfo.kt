package app.universal.patch.manager.patcher.patch

import kotlinx.collections.immutable.toImmutableList
import app.universal.patch.manager.util.PatchSelection

/**
 * A base class for storing [PatchBundle] metadata.
 */
sealed class PatchBundleInfo {
    /**
     * The name of the bundle.
     */
    abstract val name: String

    /**
     * The version of the bundle.
     */
    abstract val version: String?

    /**
     * The unique ID of the bundle.
     */
    abstract val uid: Int

    /**
     * The bundle type.
     */
    abstract val bundleType: PatchBundleType

    /**
     * The state indicating whether the bundle is enabled or disabled.
     */
    abstract val enabled: Boolean

    /**
     * The patch list.
     */
    abstract val patches: List<PatchInfo>

    /**
     * Information about a bundle and all the patches it contains.
     *
     * @see [PatchBundleInfo]
     */
    data class Global(
        override val name: String,
        override val version: String?,
        override val uid: Int,
        override val bundleType: PatchBundleType,
        override val enabled: Boolean,
        override val patches: List<PatchInfo>,
        val archiveSha256: String? = null,
        val archiveUpdatedAt: Long? = null
    ) : PatchBundleInfo() {
        // Adapted from Morphe, see third-party/NOTICE.
        // https://github.com/MorpheApp/morphe-manager/commit/dee6b79f5e249a01082e261eb3fe9512122d274e
        internal val splitBuildPackages: Set<String> by lazy {
            if (bundleType != PatchBundleType.MORPHE) return@lazy emptySet()
            val firstBuildByPackage = mutableMapOf<String, String>()
            buildSet {
                for (patch in patches) {
                    for (target in patch.compatiblePackages.orEmpty()) {
                        val build = target.formFactor ?: continue
                        val first = firstBuildByPackage.putIfAbsent(target.packageName, build)
                        if (first != null && first != build) add(target.packageName)
                    }
                }
            }
        }

        internal fun splitsBuildsOf(packageName: String): Boolean = packageName in splitBuildPackages

        /**
         * Scopes to the selected APK's build if this bundle declares distinct builds for the package.
         */
        fun forPackage(
            packageName: String,
            version: String?,
            versionCode: Long? = null,
            apkFormFactor: String? = null
        ): Scoped {
            val compatibleVersionCode = versionCode.takeIf { bundleType == PatchBundleType.MORPHE }
            val formFactor = apkFormFactor?.takeIf { splitsBuildsOf(packageName) }
            val named = patches.filter { it.compatibleWith(packageName) }
            val relevantPatches = if (formFactor == null) named else named.mapNotNull { patch ->
                val targets = patch.compatiblePackages ?: return@mapNotNull patch
                val kept = targets.filter { it.packageName == packageName && (it.formFactor == null || it.formFactor == formFactor) }
                if (kept.isEmpty()) null else patch.copy(compatiblePackages = kept.toImmutableList())
            }
            val hidden = if (relevantPatches.size == named.size) emptySet() else
                named.mapTo(mutableSetOf()) { it.name } - relevantPatches.map { it.name }.toSet()
            val compatible = mutableListOf<PatchInfo>()
            val incompatible = mutableListOf<PatchInfo>()
            val universal = mutableListOf<PatchInfo>()

            relevantPatches.forEach {
                val targetList = when {
                    it.compatiblePackages == null -> universal
                    it.supports(
                        packageName,
                        version,
                        compatibleVersionCode
                    ) -> compatible

                    else -> incompatible
                }

                targetList.add(it)
            }

            return Scoped(
                name,
                this.version,
                uid,
                bundleType,
                enabled,
                relevantPatches,
                compatible,
                incompatible,
                universal,
                hidden,
                formFactor
            )
        }
    }

    /**
     * Contains information about a bundle that is relevant for a specific package name.
     *
     * @param compatible Patches that are compatible with the specified package name and version.
     * @param incompatible Patches that are compatible with the specified package name but not version.
     * @param universal Patches that are compatible with all packages.
     * @see [PatchBundleInfo.Global.forPackage]
     * @see [PatchBundleInfo]
     */
    data class Scoped(
        override val name: String,
        override val version: String?,
        override val uid: Int,
        override val bundleType: PatchBundleType,
        override val enabled: Boolean,
        override val patches: List<PatchInfo>,
        val compatible: List<PatchInfo>,
        val incompatible: List<PatchInfo>,
        val universal: List<PatchInfo>,
        val otherBuildPatches: Set<String> = emptySet(),
        val formFactor: String? = null
    ) : PatchBundleInfo() {
        // The execution contract addresses patches by name within each bundle.
        // Prefer a compatible entry if the metadata lists several rows for that name.
        private val selectionRows: Scoped by lazy {
            val seen = mutableSetOf<String>()
            val selectableCompatible = compatible.filter { seen.add(it.name) }
            val selectableUniversal = universal.filter { seen.add(it.name) }
            val selectableIncompatible = incompatible.filter { seen.add(it.name) }
            if (seen.size == patches.size) return@lazy this

            val selectable = (selectableCompatible + selectableUniversal + selectableIncompatible).toSet()
            copy(
                patches = patches.filter { it in selectable }.distinctBy(PatchInfo::name),
                compatible = selectableCompatible,
                incompatible = selectableIncompatible,
                universal = selectableUniversal
            )
        }

        fun forSelection(): Scoped = selectionRows

        fun patchSequence(allowIncompatible: Boolean): Sequence<PatchInfo> {
            val rows = forSelection()
            return if (allowIncompatible) {
                rows.patches.asSequence()
            } else {
                sequence {
                    yieldAll(rows.compatible)
                    yieldAll(rows.universal)
                }
            }
        }
    }

    companion object Extensions {
        fun Iterable<Scoped>.selectsPackageRename(selection: PatchSelection): Boolean = any { bundle ->
            val selected = selection[bundle.uid].orEmpty()
            bundle.patches.any { patch -> patch.name in selected && patch.options.orEmpty().any { it.key == "packageName" } }
        }

        inline fun Iterable<Scoped>.toPatchSelection(
            allowIncompatible: Boolean,
            condition: (Int, PatchInfo) -> Boolean
        ): PatchSelection = this.associate { bundle ->
            val patches =
                bundle.patchSequence(allowIncompatible)
                    .mapNotNullTo(mutableSetOf()) { patch ->
                        patch.name.takeIf {
                            condition(
                                bundle.uid,
                                patch
                            )
                        }
                    }

            bundle.uid to patches
        }

        /**
         * Algorithm for determining whether all required options have been set.
         */
        inline fun Iterable<Scoped>.requiredOptionsSet(
            allowIncompatible: Boolean,
            crossinline isSelected: (Scoped, PatchInfo) -> Boolean,
            crossinline optionsForPatch: (Scoped, PatchInfo) -> Map<String, Any?>?
        ) = all bundle@{ bundle ->
            bundle
                .patchSequence(allowIncompatible)
                .filter { isSelected(bundle, it) }
                .all patch@{
                    if (it.options.isNullOrEmpty()) return@patch true
                    val opts by lazy { optionsForPatch(bundle, it).orEmpty() }

                    it.options.all { option -> option.hasRequiredValue(opts) }
                }
        }
    }
}

internal fun List<PatchBundleInfo.Scoped>.missingBuild(): String? {
    // The version safeguard handles universal patches, including when they are disabled.
    if (any { it.patches.isNotEmpty() }) return null
    return firstNotNullOfOrNull { bundle ->
        bundle.formFactor?.takeIf { bundle.otherBuildPatches.isNotEmpty() }
    }
}
