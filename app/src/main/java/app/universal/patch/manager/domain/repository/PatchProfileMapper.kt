package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.registryBundleIconSource
import app.universal.patch.manager.domain.bundles.toLegacyAwareBundleIndex

import android.util.Log
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.retainRecordedRemoteOrigins
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.network.service.bundleEndpointForExport
import app.universal.patch.manager.domain.bundles.bundleEndpointIdentity
import app.universal.patch.manager.domain.bundles.changelogVersion
import app.universal.patch.manager.patcher.morphe.MorpheRuntimeBridge
import app.universal.patch.manager.patcher.revanced.Revanced21RuntimeBridge
import app.universal.patch.manager.patcher.revanced.Revanced22RuntimeBridge
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.mergeWith
import app.universal.patch.manager.util.tag

data class PatchProfileConfiguration(
    val selection: PatchSelection,
    val options: Options,
    val missingBundles: Set<Int>,
    val changedBundles: Set<Int>,
    // Raw values awaiting an unambiguous APK/build; never pass these to a patcher.
    val pendingOptions: PatchProfilePayload? = null,
    // The picker can preview multiple APKs before the user commits a build-specific edit.
    internal val storedOptions: PatchProfilePayload? = null,
) {
    // Null means defaults. A request whose sources disappeared must open with nothing selected.
    internal val selectionForLaunch: PatchSelection?
        get() = selection.takeUnless { it.isEmpty() && missingBundles.isEmpty() }
}

// Recovered values fill missing options; never override a newer, explicit edit (including null).
internal fun PatchProfileConfiguration.applyRestoredOptionsTo(current: Options): Options = current.toMutableMap().apply {
    options.forEach { (uid, migrated) ->
        val patches = this[uid].orEmpty().toMutableMap()
        migrated.forEach { (id, values) -> patches[id] = values + patches[id].orEmpty() }
        this[uid] = patches
    }
}

/** The picker may only see a subset of sources/rows on this emission. Consume only the keys it
 * can identify; resolving a different bundle must not discard these already-deferred values. */
internal fun PatchProfilePayload.restoreVisibleOptions(scoped: Map<Int, PatchBundleInfo.Scoped>): PatchProfileConfiguration {
    val decoded = toConfiguration(scoped, emptyMap())
    val waiting = bundles.mapNotNull { entry ->
        val index = scoped[entry.bundleUid]?.storedPatchIndex.orEmpty()
        val unresolved = entry.options.filterKeys { it !in index }
        if (unresolved.isEmpty()) null else entry.copy(options = unresolved)
    }
    return decoded.copy(pendingOptions = waiting.takeIf { it.isNotEmpty() }?.let { copy(bundles = it) })
}

// Keep the stored patch key until APK metadata can distinguish aliases from canonical IDs.
// The profile mapper combines repeated UIDs and gives a canonical row per-option precedence.
internal fun PatchProfilePayload?.includingStoredOptionRows(options: Options): PatchProfilePayload? {
    if (options.isEmpty()) return this
    val rows = options.mapValues { it.value.keys }.toPayload(emptyList(), emptyMap(), options) ?: return this
    return rows.copy(bundles = this?.bundles.orEmpty() + rows.bundles)
}

/** Keep old typed IDs distinguishable from current IDs until all option sources are present.
 * An explicit canonical edit wins per key; an alias can still fill the remaining fields. */
internal fun PatchProfilePayload?.resolveWorkerOptions(
    raw: Options,
    selected: PatchSelection,
    scoped: Map<Int, PatchBundleInfo.Scoped>,
    otherEngineOptions: Options = raw,
): Options {
    val current = otherEngineOptions.toMutableMap()
    val aliases = buildMap {
        for ((uid, rows) in raw) {
            val bundle = scoped[uid]?.takeIf { it.bundleType == PatchBundleType.MORPHE } ?: continue
            val ids = selected[uid].orEmpty()
            val exact = bundle.resolveStoredOptions(rows.filterKeys(ids::contains))
            if (exact.isEmpty()) current.remove(uid) else current[uid] = exact
            val old = rows.filterKeys { it !in ids && bundle.storedPatchIndex[it]?.name?.let(ids::contains) == true }
            if (old.isNotEmpty()) put(uid, old)
        }
    }
    return includingStoredOptionRows(aliases).resolveDeferredRunOptions(current, selected, scoped)
}

// A Morphe worker receives only selected rows. Its result cannot replace the other patches' settings.
internal fun PatchBundleInfo.Scoped.optionKeysToPreserveAfterRun(selected: Set<String>): Set<String> {
    if (bundleType != PatchBundleType.MORPHE) return unresolvedMorpheOptionKeys
    return unresolvedMorpheOptionKeys + storedPatchIndex.filterValues { it.name !in selected }.keys
}

/** A downloaded APK can identify an old option name only after the picker hands off the run. */
internal fun PatchProfilePayload?.resolveDeferredRunOptions(
    current: Options,
    selected: PatchSelection,
    scoped: Map<Int, PatchBundleInfo.Scoped>,
): Options {
    val restored = this?.toConfiguration(scoped, emptyMap()) ?: return current
    val forRun = restored.options.mapValues { (uid, values) -> values.filterKeys { it in selected[uid].orEmpty() } }
        .filterValues { it.isNotEmpty() }
    if (forRun.isEmpty()) return current
    return restored.copy(options = forRun).applyRestoredOptionsTo(current)
}

fun PatchSelection.toPayload(
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>
): PatchProfilePayload? = toPayload(sources, bundleInfo, emptyMap())

fun PatchSelection.toPayload(
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    options: Options,
    includeRevision: Boolean = false
): PatchProfilePayload? {
    if (isEmpty()) return null
    val sourceMap = sources.associateBy { it.uid }
    return PatchProfilePayload(
        entries.map { (uid, patches) ->
            val source = sourceMap[uid]
            val info = bundleInfo[uid]
            val trimmedPatches = patches.map { it.trim() }.filter { it.isNotEmpty() }.sorted()
            val selected = trimmedPatches.toSet()
            val bundleOptions = options[uid].orEmpty()
            val serializedOptions = buildMap<String, Map<String, Option.SerializedValue>> {
                bundleOptions.forEach { (patchName, optionValues) ->
                    if (selected.isNotEmpty() && patchName !in selected) return@forEach
                    val serializedForPatch = mutableMapOf<String, Option.SerializedValue>()
                    optionValues.forEach { (key, value) ->
                        try {
                            serializedForPatch[key] = Option.SerializedValue.fromValue(value)
                        } catch (e: Option.SerializationException) {
                            Log.w(
                                tag,
                                "Failed to serialize option $uid:$patchName:$key",
                                e
                            )
                        }
                    }
                    if (serializedForPatch.isNotEmpty()) {
                        put(patchName, serializedForPatch.toMap())
                    }
                }
            }
            PatchProfilePayload.Bundle(
                bundleUid = uid,
                patches = trimmedPatches,
                options = serializedOptions,
                displayName = source?.displayTitle ?: info?.name,
                sourceEndpoint = (source as? RemotePatchBundle)?.endpoint,
                sourceName = source?.patchBundle?.manifestAttributes?.name ?: source?.name ?: info?.name,
                version = if (includeRevision) info?.version ?: source?.version else null,
                optionDisplayInfo = emptyMap(),
                archiveSha256 = if (includeRevision) info?.archiveSha256 else null,
                releaseTag = if (includeRevision) (source as? RemotePatchBundle)?.changelogVersion(null) else null
            )
        }
    )
}

private val PatchProfilePayload.Bundle.hasRecordedLocalName: Boolean
    get() = !sourceName.isNullOrBlank() || !displayName.isNullOrBlank()

// Only an accepted backup can use a redacted address. Store the literal origin before
// remapping so reopening a local profile never follows a removed source's sibling.
internal fun PatchProfilePayload.bindImportedBundleAliases(
    aliases: Map<String, PatchBundleSource?>
): PatchProfilePayload {
    val bound = bundles.map { row ->
        val saved = row.sourceEndpoint?.let(::bundleEndpointIdentity) ?: return@map row
        val origin = aliases[saved]?.asRemoteOrNull?.endpoint ?: return@map row
        if (origin != saved && origin.bundleEndpointForExport() == saved) row.copy(sourceEndpoint = origin) else row
    }
    return if (bound == bundles) this else copy(bundles = bound)
}

internal class ProfileSourceIndex(
    private val byUid: Map<Int, PatchBundleSource>,
    recorded: List<PatchProfilePayload.Bundle> = emptyList(),
) {
    private val byEndpoint = byUid.values.mapNotNull { source ->
        source.asRemoteOrNull?.endpoint?.let { it to source.uid }
    }.toLegacyAwareBundleIndex()

    private val localsByName by lazy {
        byUid.values.filter { it.asRemoteOrNull == null }.flatMap { source ->
            listOfNotNull(source.name, source.displayTitle, source.patchBundle?.manifestAttributes?.name)
                .map { it.trim().lowercase() }.filter(String::isNotEmpty).distinct().map { it to source }
        }.groupBy({ it.first }, { it.second })
    }

    fun sourceFor(bundle: PatchProfilePayload.Bundle): PatchBundleSource? = resolve(bundle)?.let(byUid::get)

    private fun migrationTarget(uid: Int, saved: String): String? {
        val source = byUid[uid] as? ExternalGraphqlPatchBundle ?: return null
        if (source.uid != uid) return null
        return ExternalBundleMetadataStore.migrationTarget(source.bundleDirectory, uid, saved)
    }

    // The migration record belongs to this installation. A backup must stand on its own.
    fun forExport(payload: PatchProfilePayload, recordOrigin: (String) -> Unit = {}): PatchProfilePayload {
        return payload.copy(bundles = payload.bundles.map { bundle ->
            val saved = bundle.sourceEndpoint ?: return@map bundle
            val original = migrationTarget(bundle.bundleUid, saved)?.takeIf {
                byUid[bundle.bundleUid]?.asRemoteOrNull?.endpoint == it
            } ?: saved
            recordOrigin(original)
            val endpoint = original.bundleEndpointForExport()
            if (endpoint == saved) bundle else bundle.copy(sourceEndpoint = endpoint)
        })
    }

    private fun namedLocal(bundle: PatchProfilePayload.Bundle): PatchBundleSource? {
        // Local IDs follow the archive. A shared manifest and a reused label must not move a profile.
        val direct = byUid[bundle.bundleUid]
        val recorded = bundle.sourceName?.trim()
        if (direct != null && direct.asRemoteOrNull == null && !recorded.isNullOrEmpty()) {
            val name = direct.patchBundle?.manifestAttributes?.name ?: direct.name
            if (name.trim().equals(recorded, ignoreCase = true)) return direct
        }
        return listOfNotNull(bundle.sourceName, bundle.displayName).firstNotNullOfOrNull { name ->
            localsByName[name.trim().lowercase()]?.singleOrNull()
        }
    }

    // Loading can fall back to a historical UID. Never copy hidden values to a different local source.
    fun resolveForEdit(bundle: PatchProfilePayload.Bundle): Int? =
        if (bundle.sourceEndpoint.isNullOrBlank() && bundle.hasRecordedLocalName) namedLocal(bundle)?.uid
        else sourceFor(bundle)?.uid

    // A vacant slot can label a missing source, but cannot identify two different origins.
    // Resolve live moves first so a remapped sibling does not displace the only missing row.
    private val disputedIds = recorded.filter { it.bundleUid !in byUid }.groupBy { it.bundleUid }
        .filterValues { rows ->
            rows.size > 1 && rows.filter { resolveCandidate(it) == it.bundleUid }
                .map { it.sourceEndpoint?.normalizedBundleEndpoint() }.distinct().size > 1
        }.keys

    fun resolve(bundle: PatchProfilePayload.Bundle): Int? =
        resolveCandidate(bundle)?.takeUnless { it in disputedIds }

    private fun resolveCandidate(bundle: PatchProfilePayload.Bundle): Int? {
        val uid = bundle.bundleUid
        val direct = byUid[uid]
        val saved = bundle.sourceEndpoint
        val endpoint = saved?.normalizedBundleEndpoint()
        if (saved == null || endpoint == null) {
            if (!bundle.hasRecordedLocalName) return uid
            // A unique name survives imports with reassigned IDs. Allow in-place local renames
            // when there is no such match, but never follow a recycled ID to a remote.
            return namedLocal(bundle)?.uid ?: uid.takeIf { direct?.asRemoteOrNull == null }
        }
        val current = direct?.asRemoteOrNull?.endpoint
        if (current?.normalizedBundleEndpoint() == endpoint) return uid

        // A verified transition at this UID takes precedence over the GitHub default.
        // If its target changed, do not redirect the saved options to a same-path repository.
        val legacy = legacyDiscoveryEndpoint(saved)
        migrationTarget(uid, saved)?.let { target -> return uid.takeIf { current == target } }
        byEndpoint[endpoint]?.let { return it }
        val migrated = legacy?.let { discoveryRegistryMigration(it)?.endpoint }
        if (legacy != null && migrated != null) {
            // A hostless backup cannot distinguish GitHub from another host at the same path,
            // even if the import happened to assign GitHub the old UID.
            if (legacy.repositoryPath != null && byUid.values.any { candidate ->
                val url = candidate.asRemoteOrNull?.endpoint ?: return@any false
                val source = registryBundleIconSource(url)?.sourceUrl ?: return@any false
                discoveryRegistryMigration(legacy, source)?.sourceUrl != legacy.sourceUrl
            }) return null
            if (current == migrated) return uid
            byUid.values.singleOrNull { it.asRemoteOrNull?.endpoint == migrated }?.let { return it.uid }
        }
        // Keep an unoccupied historical ID for a missing-source notice. Never bind to a
        // different source at that ID, even when it has patches with identical names.
        return uid.takeIf { direct == null }
    }
}

internal data class ProfileLaunchAvailability(
    val availableBundleCount: Int,
    val containsUniversalPatches: Boolean,
)

internal fun PatchProfilePayload.launchAvailability(
    sources: Map<Int, PatchBundleSource>,
    scopedBundles: Map<Int, PatchBundleInfo.Scoped>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
): ProfileLaunchAvailability {
    val index = ProfileSourceIndex(sources)
    val available = bundles.mapNotNull { bundle ->
        val uid = index.sourceFor(bundle)?.uid ?: return@mapNotNull null
        scopedBundles[uid]?.let { bundle to it }
    }
    val containsUniversal = available.any { (bundle, info) ->
        val universalNames = (info.patches.asSequence() + bundleInfo[info.uid]?.patches.orEmpty().asSequence())
            .filter { it.compatiblePackages == null }
            .mapTo(mutableSetOf()) { it.name.trim().lowercase() }
        bundle.patches.any { name ->
            info.storedPatchIndex[name]?.let { it.compatiblePackages == null } == true ||
                name.trim().lowercase() in universalNames
        }
    }
    return ProfileLaunchAvailability(available.size, containsUniversal)
}

fun PatchProfilePayload.remapAndExtractSelection(
    sources: List<PatchBundleSource>,
    signatures: Map<Int, ProfileBundleSignature>
): Pair<PatchProfilePayload, PatchSelection> {
    val remapped = remapLocalBundles(sources, signatures)
    val index = ProfileSourceIndex(sources.associateBy { it.uid }, remapped.bundles)
    val selection = buildMap<Int, Set<String>> {
        remapped.bundles.forEach { bundle ->
            val resolvedUid = index.resolve(bundle) ?: return@forEach
            val patches = bundle.patches
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            if (patches.isNotEmpty()) {
                put(resolvedUid, get(resolvedUid).orEmpty() + patches)
            }
        }
    }
    return remapped to selection
}

internal fun PatchSelection.mergeWithRemappedSelection(
    originalPayload: PatchProfilePayload,
    remappedPayload: PatchProfilePayload,
    remappedSelection: PatchSelection,
    sources: List<PatchBundleSource>
): PatchSelection {
    val index = ProfileSourceIndex(sources.associateBy { it.uid }, remappedPayload.bundles)
    val destinations = originalPayload.bundles.zip(remappedPayload.bundles)
        .groupBy({ it.first.bundleUid }, { index.resolve(it.second) to it.first.patches })
    val stored = buildMap<Int, Set<String>> {
        for ((uid, patches) in this@mergeWithRemappedSelection) {
            val rows = destinations[uid]
            val target = if (rows == null) uid else rows.mapNotNull { it.first }.distinct().singleOrNull() ?: continue
            val retained = if (rows != null && rows.any { it.first == null }) {
                // Only the live owner of this slot can keep applied-only keys. Never move an
                // unattributed key to another UID or revive a displaced sibling's patches.
                val (missing, live) = rows.partition { it.first == null }
                val missingKeys = missing.flatMap { it.second }.mapTo(mutableSetOf()) { it.trim() }
                val liveKeys = live.flatMap { it.second }.mapTo(mutableSetOf()) { it.trim() }
                patches.filter { it.trim() in liveKeys || (target == uid && it.trim() !in missingKeys) }
            } else patches
            put(target, get(target).orEmpty() + retained)
        }
    }
    // Only the stored rows use the original IDs. Applying this mapping twice swaps rows back.
    return stored.mergeWith(remappedSelection)
}

/** The payload and applied rows must use the same IDs, including after a later repair. */
internal fun PatchProfilePayload.resolveSavedSelection(
    stored: PatchSelection,
    sources: List<PatchBundleSource>,
    signatures: Map<Int, ProfileBundleSignature>,
): Pair<PatchProfilePayload, PatchSelection> {
    val (remapped, selected) = remapAndExtractSelection(sources, signatures)
    val merged = stored.mergeWithRemappedSelection(this, remapped, selected, sources)
    return remapped.retainRecordedRemoteOrigins(this) to merged
}

// Titles also become APK filenames. A saved endpoint can contain a temporary signature.
internal val PatchProfilePayload.Bundle.recordedSourceTitle: String?
    get() = displayName?.takeIf(String::isNotBlank) ?: sourceName?.takeIf(String::isNotBlank)

/** Keep records whose numeric slot was reused out of the live map, but available for explicit repair. */
internal class RecordedSourceRows(
    val resolved: Map<Int, List<PatchProfilePayload.Bundle>>,
    val displaced: List<PatchProfilePayload.Bundle>,
    val sourcesForAppliedRows: Map<Int, PatchBundleSource>,
) {
    // Preserve the display row, but keep every revision when saved UIDs converge.
    val byId = resolved.mapValues { (_, rows) -> rows.last() }

    fun groupedRepairs(): List<DisplacedRepair> {
        // Vacant IDs still appear in the applied list. A remote origin split across slots
        // must be repaired together, whether or not another source reused any of them.
        val vacant = resolved.filterKeys { it !in sourcesForAppliedRows }
        val remote = vacant.values.flatten().filter { it.sourceEndpoint?.normalizedBundleEndpoint() != null }
        return (displaced + remote).displacedRepairs().mapNotNull { repair ->
            val ids = repair.rows.mapTo(mutableSetOf()) { it.bundleUid }
            // A single vacant slot keeps the ordinary repair and developer override.
            if (ids.size == 1 && ids.first() in vacant) null
            else repair.copy(vacantUids = ids.intersect(vacant.keys))
        }
    }
}

internal fun PatchProfilePayload?.recordedSourceRows(sources: List<PatchBundleSource>): RecordedSourceRows {
    val sourcesById = sources.associateBy { it.uid }
    val index = ProfileSourceIndex(sourcesById, this?.bundles.orEmpty())
    val resolved = mutableMapOf<Int, MutableList<PatchProfilePayload.Bundle>>()
    val displaced = mutableListOf<PatchProfilePayload.Bundle>()
    for (bundle in this?.bundles.orEmpty()) {
        val id = index.resolve(bundle)
        if (id == null) displaced += bundle else resolved.getOrPut(id) { mutableListOf() }.add(bundle)
    }
    // A UID-only record may use a live remote, just like a legacy selection with no snapshot.
    // Hide a reused ID only when no recorded row actually resolved to that ID.
    val displacedOnly = displaced.mapTo(mutableSetOf()) { it.bundleUid } - resolved.keys
    return RecordedSourceRows(resolved, displaced, sourcesById - displacedOnly)
}

// Keep the original rows for stale-dialog checks and for moving each row's own options and evidence.
internal data class DisplacedRepair(
    val rows: List<PatchProfilePayload.Bundle>,
    val vacantUids: Set<Int> = emptySet(),
) {
    val saved = rows.first()
    val patches = rows.flatMap { it.patches }.map { it.trim() }.filter(String::isNotEmpty).toSet()
    // Reopening looks up the raw keys, including those used to deserialize options.
    val requiredKeys = rows.flatMapTo(mutableSetOf()) { it.patches }
    val coveredUids: Set<Int> = rows.mapTo(mutableSetOf()) { it.bundleUid } + vacantUids
}

internal fun List<PatchProfilePayload.Bundle>.displacedRepairs(): List<DisplacedRepair> =
    groupBy { row ->
        // Remote names may change between revisions. Local names alone cannot identify an archive.
        val endpoint = row.sourceEndpoint?.normalizedBundleEndpoint()
        if (endpoint != null) null to endpoint
        else row.bundleUid to (row.sourceName?.takeIf(String::isNotBlank) ?: row.displayName)?.trim()?.lowercase()
    }.values.map(::DisplacedRepair).filter { it.patches.isNotEmpty() }

private fun PatchProfilePayload.Bundle.withSource(target: PatchBundleSource) = copy(
    bundleUid = target.uid,
    displayName = target.displayTitle,
    sourceName = target.patchBundle?.manifestAttributes?.name ?: target.name,
    sourceEndpoint = target.asRemoteOrNull?.endpoint,
    revisionFromOtherSource = revisionFromOtherSource ||
        ((!releaseTag.isNullOrBlank() || !version.isNullOrBlank()) &&
            sourceEndpoint?.normalizedBundleEndpoint() != target.asRemoteOrNull?.endpoint?.normalizedBundleEndpoint()),
)

// A marker follows only keys that the repair adds. The target keeps its own origins,
// including any markers it already had for the same keys.
private fun PatchProfilePayload.Bundle.moveTo(
    target: PatchBundleSource, existing: Set<String>,
): PatchProfilePayload.Bundle? {
    if (!repatchOnly && !appliedOnly) return withSource(target)
    // A legacy snapshot proves application at its original source only.
    val added = patches.filterNot { it.trim() in existing }
    return if (added.isEmpty()) null else copy(patches = added, repatchOnly = true, appliedOnly = false).withSource(target)
}

internal fun PatchProfilePayload?.repairKeys(
    currentUid: Int, selection: PatchSelection, sources: List<PatchBundleSource>,
): Set<String> = buildSet {
    addAll(selection[currentUid].orEmpty())
    // Applied rows are trimmed. Option restoration also needs the original keys.
    recordedSourceRows(sources).resolved[currentUid].orEmpty().forEach { addAll(it.patches) }
}

internal fun PatchBundleInfo.Global.acceptsSavedRepair(
    required: Set<String>, packageName: String,
): Boolean {
    if (!enabled || required.isEmpty()) return false
    val index = forPackage(packageName, null).storedPatchIndex
    return required.all { it.isNotBlank() && it in index }
}

/** Repair the resolved pair together so applied-only keys retain their origin after reopening. */
internal fun PatchProfilePayload?.repairSavedBundle(
    selection: PatchSelection,
    currentUid: Int,
    target: PatchBundleSource,
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    displaced: DisplacedRepair?,
    packageName: String? = null,
    allowIncompatible: Boolean = false,
): Pair<PatchProfilePayload, PatchSelection>? {
    val recorded = recordedSourceRows(sources)
    // An old single-slot dialog cannot split a grouped origin, even with an override.
    val grouped = recorded.groupedRepairs()
    if (displaced == null && grouped.any { currentUid in it.coveredUids }) return null
    val updated = selection.toMutableMap()
    // Never remove the applied row belonging to a recycled ID's live owner.
    displaced?.vacantUids?.forEach { uid ->
        if (!displaced.patches.containsAll(updated[uid].orEmpty())) return null
        updated.remove(uid)
    }
    val moved = displaced?.patches ?: updated.remove(currentUid).orEmpty()
    if (moved.isEmpty()) return null
    val existing = updated[target.uid].orEmpty()
    updated[target.uid] = existing + moved
    val payload = if (displaced != null) {
        if (allowIncompatible || this == null || packageName == null || displaced.saved.bundleUid != currentUid) return null
        if (bundleInfo[target.uid]?.acceptsSavedRepair(displaced.requiredKeys, packageName) != true) return null
        repairDisplacedSource(displaced.saved, target, sources, existing, displaced) ?: return null
    } else {
        if (!allowIncompatible) {
            if (packageName == null) return null
            val required = repairKeys(currentUid, selection, sources)
            if (bundleInfo[target.uid]?.acceptsSavedRepair(required, packageName) != true) return null
        }
        val added = moved - existing
        val original = this ?: PatchProfilePayload(emptyList())
        original.repairAppliedSource(currentUid, target, sources, added, existing)
    }
    // Deleting a source cascades its applied rows. Snapshot only independent keys not
    // already represented by a live record, never the keys this repair just moved.
    val independent = selection.mapValues { (uid, keys) ->
        val saved = recorded.resolved[uid].orEmpty().flatMapTo(mutableSetOf()) { row -> row.patches.map(String::trim) }
        keys - saved
    }.filter { (uid, keys) ->
        keys.isNotEmpty() && uid in recorded.sourcesForAppliedRows && (displaced != null || uid != currentUid)
    }
    val snapshots = independent.toPayload(sources, bundleInfo)?.bundles.orEmpty().map { it.copy(appliedOnly = true) }
    return payload.copy(bundles = snapshots + payload.bundles) to updated
}

internal fun PatchProfilePayload.repairAppliedSource(
    currentUid: Int, target: PatchBundleSource, sources: List<PatchBundleSource>,
    addedKeys: Set<String> = emptySet(), existing: Set<String> = emptySet(),
): PatchProfilePayload {
    val index = ProfileSourceIndex(sources.associateBy { it.uid }, bundles)
    val unrecorded = addedKeys.toMutableSet()
    // Applied patches are the union of resolved rows, not every row with the historical UID.
    val repaired = bundles.mapNotNull { row ->
        if (index.resolve(row) != currentUid) return@mapNotNull row
        row.patches.forEach { unrecorded.remove(it.trim()) }
        if (currentUid == target.uid) row.withSource(target) else row.moveTo(target, existing)
    }
    if (unrecorded.isEmpty() || currentUid == target.uid) return copy(bundles = repaired)
    // Keep the genuine target record last for its display version and archived labels.
    val extra = PatchProfilePayload.Bundle(target.uid, unrecorded.sorted(), emptyMap(), repatchOnly = true)
    return copy(bundles = listOf(extra.withSource(target)) + repaired)
}

internal fun PatchProfilePayload.repairDisplacedSource(
    saved: PatchProfilePayload.Bundle, target: PatchBundleSource, sources: List<PatchBundleSource>,
    existing: Set<String> = emptySet(),
    expected: DisplacedRepair? = null,
): PatchProfilePayload? {
    val current = recordedSourceRows(sources).groupedRepairs().singleOrNull { saved in it.rows }
        ?: return null
    if (expected != null && current != expected) return null
    return copy(bundles = bundles.mapNotNull { row -> if (row in current.rows) row.moveTo(target, existing) else row })
}

/** Scheduled version checks and the stored-row fallback must see the same live source IDs. */
internal fun PatchProfilePayload.resolveBatchSourceRows(
    stored: PatchSelection, sources: List<PatchBundleSource>, signatures: Map<Int, ProfileBundleSignature>,
): Pair<PatchProfilePayload, PatchSelection> {
    val mapped = remapLocalBundles(sources, signatures)
    val byId = sources.associateBy { it.uid }
    val index = ProfileSourceIndex(byId)
    val live = mapped.bundles.filter { it.bundleUid in byId && index.resolve(it) == it.bundleUid }
    val storedRows = stored.mergeWithRemappedSelection(this, mapped, emptyMap(), sources).filterKeys(byId::containsKey)
    // Independent snapshots back up Room, not the user's explicit patch configuration.
    // Keep them in the fallback even after a cascade, without expanding a genuine request.
    if (live.any { it.appliedOnly } && live.any { !it.appliedOnly && !it.repatchOnly }) {
        val (snapshots, request) = live.partition { it.appliedOnly }
        val fallback = snapshots.groupBy { it.bundleUid }.mapValues { (_, rows) ->
            rows.flatMapTo(mutableSetOf()) { it.patches }
        }
        return mapped.copy(bundles = request) to storedRows.mergeWith(fallback)
    }
    return mapped.copy(bundles = live) to storedRows
}

fun PatchProfile.toConfiguration(
    bundles: Map<Int, PatchBundleInfo.Scoped>,
    sources: Map<Int, PatchBundleSource>
): PatchProfileConfiguration = payload.toConfiguration(bundles, sources)

fun PatchProfilePayload.toConfiguration(
    bundleInfo: Map<Int, PatchBundleInfo.Scoped>,
    sources: Map<Int, PatchBundleSource>,
    forPicker: Boolean = false,
): PatchProfileConfiguration {
    val selection = mutableMapOf<Int, MutableSet<String>>()
    val options = mutableMapOf<Int, MutableMap<String, MutableMap<String, Any?>>>()
    val missingBundles = mutableSetOf<Int>()
    val changedBundles = mutableSetOf<Int>()
    val pendingOptions = mutableListOf<PatchProfilePayload.Bundle>()
    val previewRows = if (forPicker) mutableListOf<PatchProfilePayload.Bundle>() else null
    val index = ProfileSourceIndex(sources, bundles)

    // Several historical bundle UIDs can now point at the same source. Merge their raw entries
    // first so selections are additive and a canonical option wins even across payload entries.
    val entriesBySource = bundles.groupBy { entry ->
        val uid = if (forPicker) index.sourceFor(entry)?.uid else index.resolve(entry)
        uid?.takeIf(bundleInfo::containsKey)
    }
    entriesBySource.forEach { (resolvedUid, entries) ->
        if (resolvedUid == null) {
            entries.mapTo(missingBundles) { it.bundleUid }
            return@forEach
        }
        val info = bundleInfo.getValue(resolvedUid)
        val patchMetadata = info.storedPatchIndex
        val patchKeys = entries.flatMapTo(linkedSetOf()) { it.patches }
        val storedOptions = entries.singleOrNull()?.options ?: buildMap<String, Map<String, Option.SerializedValue>> {
            for (entry in entries) for ((key, values) in entry.options) put(key, get(key).orEmpty() + values)
        }

        // A phone APK can resolve a legacy name differently from a later TV APK. Keep the
        // original key for picker previews, but use canonical IDs for execution and exports.
        if (previewRows != null && storedOptions.isNotEmpty()) {
            previewRows += PatchProfilePayload.Bundle(resolvedUid, emptyList(), storedOptions)
        }
        val selectedPatches = patchKeys.mapNotNull { key ->
            patchMetadata[key]?.let { if (forPicker) key else it.name }
        }.toMutableSet()

        // Keep an unresolved old name pending for a later APK attachment, but never bind it
        // to either variant or deserialize its options until that build is known.
        val pendingKeys = info.unresolvedMorpheOptionKeys
        selection[resolvedUid] = (selectedPatches + patchKeys.filter { it in pendingKeys }).toMutableSet()
        val deferred = storedOptions.filterKeys { it in pendingKeys }
        if (deferred.isNotEmpty()) pendingOptions += PatchProfilePayload.Bundle(resolvedUid, emptyList(), deferred)

        val bundleOptions = mutableMapOf<String, MutableMap<String, Any?>>()
        var bundleChanged = patchKeys.any { it !in patchMetadata }

        // Match the runtime when two historical keys supply the same option.
        storedOptions.toSortedMap().forEach { (patchName, optionValues) ->
            val patchInfo = patchMetadata[patchName] ?: run {
                bundleChanged = true
                return@forEach
            }
            val optionMetadata = patchInfo.options?.associateBy { it.key } ?: emptyMap()

            optionValues.forEach { (key, serialized) ->
                if (patchName != patchInfo.name && key in storedOptions[patchInfo.name].orEmpty()) return@forEach
                val option = optionMetadata[key] ?: run {
                    bundleChanged = true
                    return@forEach
                }
                val value = try {
                    serialized.deserializeFor(option)
                } catch (e: Option.SerializationException) {
                    Log.w(
                        tag,
                        "Failed to deserialize option $patchName:$key for bundle $resolvedUid",
                        e
                    )
                    bundleChanged = true
                    return@forEach
                }

                bundleOptions
                    .getOrPut(patchInfo.name, ::mutableMapOf)[key] = value
            }
        }

        if (bundleOptions.isNotEmpty()) {
            options[resolvedUid] = bundleOptions
        }

        if (bundleChanged) {
            changedBundles += resolvedUid
        }
    }

    return PatchProfileConfiguration(
        selection = selection.mapValues { it.value.toSet() },
        options = options.mapValues { bundleEntry ->
            bundleEntry.value.mapValues { it.value.toMap() }
        },
        missingBundles = missingBundles,
        changedBundles = changedBundles,
        pendingOptions = pendingOptions.takeIf { it.isNotEmpty() }?.let { PatchProfilePayload(it) },
        storedOptions = previewRows?.takeIf { it.isNotEmpty() }?.let { PatchProfilePayload(it) },
    )
}

fun PatchProfilePayload.remapLocalBundles(
    sources: List<PatchBundleSource>,
    signatures: Map<Int, ProfileBundleSignature> = emptyMap()
): PatchProfilePayload {
    if (bundles.isEmpty()) return this

    val localSources = sources.filter { it.asRemoteOrNull == null }
    var changed = false

    val resolvedSignatures = signatures.toMutableMap()
    localSources.forEach { source ->
        if (resolvedSignatures.containsKey(source.uid)) return@forEach
        val bundle = source.patchBundle ?: return@forEach
        val revanced22Names = runCatching { Revanced22RuntimeBridge.loadMetadata(bundle.patchesJar) }
            .getOrNull()
        val revanced21Names = if (revanced22Names == null) {
            runCatching { Revanced21RuntimeBridge.loadMetadata(bundle.patchesJar) }.getOrNull()
        } else null
        val morpheNames = if (revanced22Names == null && revanced21Names == null) {
            runCatching { MorpheRuntimeBridge.loadMetadata(bundle.patchesJar) }.getOrNull()
        } else null
        val patches = revanced22Names ?: revanced21Names ?: morpheNames
        if (!patches.isNullOrEmpty()) resolvedSignatures[source.uid] = patches.profileSignature()
    }

    val byUid = sources.associateBy { it.uid }
    val index = ProfileSourceIndex(byUid)
    val remappedBundles = bundles.map { bundle ->
        if (!bundle.sourceEndpoint.isNullOrBlank()) {
            val uid = index.resolve(bundle)
            if (uid == null || uid == bundle.bundleUid) return@map bundle
            changed = true
            return@map bundle.copy(bundleUid = uid)
        }
        val target = index.sourceFor(bundle)
        if (target?.asRemoteOrNull != null) return@map bundle
        if (target != null) {
            val updated = bundle.copy(
                bundleUid = target.uid,
                displayName = target.displayTitle,
                sourceName = target.patchBundle?.manifestAttributes?.name ?: target.name,
                sourceEndpoint = null,
                optionDisplayInfo = bundle.optionDisplayInfo
            )
            if (updated != bundle) changed = true
            return@map updated
        }

        val normalizedSignature = bundle.patches.map { it.trim().lowercase() }.toSet()
        if (normalizedSignature.isEmpty()) return@map bundle
        val candidates = localSources.filter { source ->
            resolvedSignatures[source.uid]?.acceptedKeys?.containsAll(normalizedSignature) == true
        }
        // The profile lists selected patches, not every patch the old source supplied. Its
        // aliases can identify a unique source, but don't rank ambiguous sources by size.
        // Keep the pre-migration ordering when all candidates match the current keys.
        val signatureMatch = candidates.singleOrNull() ?: candidates.takeIf { matches ->
            matches.all { resolvedSignatures.getValue(it.uid).currentKeys.containsAll(normalizedSignature) }
        }?.minByOrNull { resolvedSignatures.getValue(it.uid).currentKeys.size }

        if (signatureMatch != null) {
            val updated = bundle.copy(
                bundleUid = signatureMatch.uid,
                displayName = signatureMatch.displayTitle,
                sourceName = signatureMatch.patchBundle?.manifestAttributes?.name ?: signatureMatch.name,
                sourceEndpoint = null,
                optionDisplayInfo = bundle.optionDisplayInfo
            )
            if (updated != bundle) changed = true
            updated
        } else bundle
    }

    return if (changed) copy(bundles = remappedBundles) else this
}

/** Historical keys may identify a source without selecting either same-name variant. */
class ProfileBundleSignature internal constructor(
    internal val currentKeys: Set<String>,
    val acceptedKeys: Set<String>,
)

internal fun List<PatchInfo>.profileSignature(): ProfileBundleSignature {
    val current = mapTo(mutableSetOf()) { it.name.trim().lowercase() }
    if (none { it.legacyMorpheName != null || it.formerMorpheIds.isNotEmpty() }) {
        return ProfileBundleSignature(current, current)
    }
    val legacy = mapTo(mutableSetOf()) { (it.legacyMorpheName ?: it.name).trim().lowercase() }
    val accepted = flatMapTo(mutableSetOf()) { patch -> patch.formerMorpheIds.map { it.trim().lowercase() } }
    return ProfileBundleSignature(current, current + legacy + accepted)
}

fun Map<Int, PatchBundleInfo.Global>.toSignatureMap(noRuntimeInspection: List<PatchBundleSource> = emptyList()) =
    mapValuesTo(mutableMapOf()) { (_, info) -> info.patches.profileSignature() }.apply {
        val missing = ProfileBundleSignature(emptySet(), emptySet())
        for (source in noRuntimeInspection) if (source.asRemoteOrNull == null) putIfAbsent(source.uid, missing)
    }

private fun String.normalizedBundleEndpoint(): String? =
    bundleEndpointIdentity(this).trimEnd('/').takeIf(String::isNotBlank)

