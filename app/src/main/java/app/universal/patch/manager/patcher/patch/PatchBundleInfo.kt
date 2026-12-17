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
        private val anyPackageBuilds by lazy { patches.flatMap { it.anyPackageFormFactors.filterNotNull() }.toSet() }

        internal val splitBuildPackages: Set<String> by lazy {
            if (bundleType != PatchBundleType.MORPHE) return@lazy emptySet()
            val firstBuildByPackage = mutableMapOf<String, String>()
            buildSet {
                for (patch in patches) {
                    for (target in patch.compatiblePackages.orEmpty()) {
                        if (anyPackageBuilds.size > 1) add(target.packageName)
                        val build = target.formFactor ?: continue
                        val first = firstBuildByPackage.putIfAbsent(target.packageName, build)
                        if ((first != null && first != build) || anyPackageBuilds.any { it != build }) add(target.packageName)
                    }
                }
            }
        }

        internal fun splitsBuildsOf(packageName: String): Boolean = packageName in splitBuildPackages ||
            (bundleType == PatchBundleType.MORPHE && anyPackageBuilds.size > 1)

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
            val relevantPatches = named.mapNotNull { patch ->
                val wildcards = patch.anyPackageFormFactors
                if (wildcards.isEmpty() && (formFactor == null || patch.compatiblePackages == null)) return@mapNotNull patch
                val kept = patch.compatiblePackages.orEmpty().filter { it.packageName == packageName &&
                    (formFactor == null || it.formFactor == null || it.formFactor == formFactor) }
                val matchingFactors = wildcards.filterTo(mutableSetOf()) { formFactor == null || it == null || it == formFactor }
                when {
                    // Universal in the package picker does not mean universal across APK builds.
                    matchingFactors.isNotEmpty() && kept.isEmpty() ->
                        patch.copy(compatiblePackages = null, anyPackageFormFactors = matchingFactors)
                    matchingFactors.isNotEmpty() -> patch.copy(compatiblePackages = (kept + matchingFactors.map {
                        CompatiblePackage(packageName, null, formFactor = it)
                    }).toImmutableList(), anyPackageFormFactors = emptySet())
                    kept.isEmpty() -> null
                    else -> patch.copy(compatiblePackages = kept.toImmutableList(), anyPackageFormFactors = emptySet())
                }
            }
            fun List<PatchInfo>.storedKeys() = flatMapTo(mutableSetOf()) {
                it.formerMorpheIds + listOfNotNull(it.name, it.legacyMorpheName)
            }
            val hidden = if (relevantPatches.size == named.size) emptySet() else
                named.storedKeys() - relevantPatches.storedKeys()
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
                formFactor,
                hiddenVariants = if (hidden.isEmpty()) emptyList() else named.filter { it.name in hidden }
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
        val formFactor: String? = null,
        // Compute before UI preferences hide any rows. A hidden sibling must not make a legacy
        // selection look unambiguous. Data-class copies retain the original scoped ambiguity.
        val ambiguousMorpheNames: Set<String> = patches.flatMap { (it.formerMorpheIds + listOfNotNull(it.legacyMorpheName)).distinct() }
            .groupingBy { it }.eachCount().filterValues { it > 1 }.keys,
        private val hiddenVariants: List<PatchInfo> = emptyList(),
    ) : PatchBundleInfo() {
        /** Use the same metadata snapshot that classified the downloaded APK. A hidden key
         * can be dropped only when a selected visible variant covers that exact sibling. */
        internal fun narrowDownloadedVariants(keys: Set<String>): Set<String> {
            if (hiddenVariants.isEmpty() || keys.none { it in otherBuildPatches }) return keys
            val activeNames = keys.mapNotNullTo(mutableSetOf()) { storedPatchIndex[it]?.legacyMorpheName }
            if (activeNames.isEmpty()) return keys
            val hiddenFamilies = buildMap<String, String?> {
                for (patch in hiddenVariants) for (id in patch.formerMorpheIds.distinct()) {
                    // Multiple owners of a former ID: leave it unresolved for the warning.
                    put(id, if (containsKey(id)) null else patch.legacyMorpheName)
                }
                for (patch in hiddenVariants) put(patch.name, patch.legacyMorpheName)
            }
            return keys.filterNotTo(mutableSetOf()) { it in otherBuildPatches && hiddenFamilies[it] in activeNames }
        }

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

        // Keep these option rows untouched until a specific APK identifies their owner.
        internal val unresolvedMorpheOptionKeys get() = ambiguousMorpheNames + otherBuildPatches

        // Resolve old selections/options only after scoping to the actual package and build.
        // Never choose a first/last row or apply one set of options to multiple variants.
        val storedPatchIndex: Map<String, PatchInfo> by lazy {
            buildMap {
                forSelection().patches.forEach { put(it.name, it) }
                patches.forEach { patch ->
                    for (alias in patch.formerMorpheIds + listOfNotNull(patch.legacyMorpheName)) {
                        if (alias !in ambiguousMorpheNames) putIfAbsent(alias, patch)
                    }
                }
            }
        }

        internal fun resolveStoredSelection(keys: Set<String>) =
            keys.mapNotNullTo(mutableSetOf()) { storedPatchIndex[it]?.name }

        /** Use only unambiguous patch keys in this APK scope, never a display label. */
        internal fun resolveStoredOptions(
            options: Map<String, Map<String, Any?>>,
        ): Map<String, Map<String, Any?>> {
            val resolved = mutableMapOf<String, MutableMap<String, Any?>>()
            // Historical keys can coexist. Match the runtime's lexical tie-break between aliases.
            for ((storedKey, values) in options.toSortedMap()) {
                val patch = storedPatchIndex[storedKey] ?: continue
                val currentValues = options[patch.name].orEmpty()
                val validKeys = patch.options.orEmpty().mapTo(mutableSetOf()) { it.key }
                for ((key, value) in values) {
                    // A current value (including null) wins only for that particular option.
                    if (storedKey != patch.name && key in currentValues) continue
                    if (key !in validKeys) continue
                    resolved.getOrPut(patch.name, ::mutableMapOf)[key] = value
                }
            }
            return resolved
        }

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

/** Keep unresolved keys for review. The Morphe runtime rejects them before applying any patch. */
internal data class PreflightPatchSelection(
    val requested: PatchSelection,
    val available: PatchSelection,
    val missing: Set<String>,
    val canProceed: Boolean,
)

internal fun PatchSelection.resolveForPreflight(bundles: Map<Int, PatchBundleInfo.Scoped>): PreflightPatchSelection {
    val available = mutableMapOf<Int, Set<String>>()
    val missing = mutableSetOf<String>()
    var canProceed = true
    val requested = mapValues { (uid, keys) ->
        val bundle = bundles[uid]
        val index = bundle?.storedPatchIndex.orEmpty()
        val known = mutableSetOf<String>()
        val all = mutableSetOf<String>()
        for (key in keys) {
            val id = index[key]?.name
            if (id == null) {
                missing += key
                if (bundle?.bundleType == PatchBundleType.MORPHE) canProceed = false
            } else {
                known += id
            }
            all += id ?: key
        }
        if (known.isNotEmpty()) available[uid] = known
        all
    }
    return PreflightPatchSelection(requested, available, missing, canProceed)
}

/** A scoped reset can leave only another build's rows in Room. In that case the active
 * build follows defaults (null), not an explicit empty selection. Never filter raw imports. */
internal fun PatchSelection.forEditedBuilds(
    bundles: Iterable<PatchBundleInfo.Scoped>, editedBuilds: Map<Int, Set<String>>,
): PatchSelection? {
    if (editedBuilds.isEmpty() || isEmpty()) return this
    var active: MutableMap<Int, Set<String>>? = null
    for (bundle in bundles) {
        val keys = this[bundle.uid] ?: continue
        if (bundle.formFactor !in editedBuilds[bundle.uid].orEmpty() || keys.none { it in bundle.otherBuildPatches }) continue
        val visible = keys - bundle.otherBuildPatches
        val result = active ?: toMutableMap().also { active = it }
        if (visible.isEmpty()) result.remove(bundle.uid) else result[bundle.uid] = visible
    }
    val result = active ?: return this
    return result.takeIf { rows -> rows.values.any { it.isNotEmpty() } }
}

/** A concrete picker save owns only the visible build. Imported or unscoped requests still
 * need a matching sibling before a hidden key can be ignored, even with shared patches. */
internal fun PatchSelection.needsMatchingMorpheBuild(
    bundles: Iterable<PatchBundleInfo.Scoped>,
    editedBuilds: Map<Int, Set<String>> = emptyMap(),
) =
    bundles.any { bundle ->
        val keys = this[bundle.uid].orEmpty()
        keys.isNotEmpty() && bundle.bundleType == PatchBundleType.MORPHE &&
            (keys.any { it in bundle.ambiguousMorpheNames } ||
                (bundle.formFactor !in editedBuilds[bundle.uid].orEmpty() &&
                    bundle.narrowDownloadedVariants(keys).any { it in bundle.otherBuildPatches }))
    }

internal fun List<PatchBundleInfo.Scoped>.missingBuild(): String? {
    // The version safeguard handles universal patches, including when they are disabled.
    if (any { it.patches.isNotEmpty() }) return null
    return firstNotNullOfOrNull { bundle ->
        bundle.formFactor?.takeIf { bundle.otherBuildPatches.isNotEmpty() }
    }
}
