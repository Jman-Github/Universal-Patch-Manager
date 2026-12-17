package app.universal.patch.manager.domain.repository

import android.util.Log
import app.universal.patch.manager.data.room.AppDatabase
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.options.OptionGroup
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.tag
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map

class PatchOptionsRepository(
    db: AppDatabase,
    private val patchOptionInputManager: PatchOptionInputManager
) {
    private val dao = db.optionDao()
    private val resetEventsFlow = MutableSharedFlow<ResetEvent>(extraBufferCapacity = 4)
    val resetEvents: SharedFlow<ResetEvent> = resetEventsFlow.asSharedFlow()

    private suspend fun getOrCreateGroup(bundleUid: Int, packageName: String) =
        dao.getGroupId(bundleUid, packageName) ?: OptionGroup(
            uid = AppDatabase.generateUid(),
            patchBundle = bundleUid,
            packageName = packageName
        ).also { dao.createOptionGroup(it) }.uid

    internal suspend fun getOptionConfiguration(
        packageName: String,
        scopedBundles: Map<Int, PatchBundleInfo.Scoped>,
    ): PatchProfileConfiguration = storedOptionPayload(packageName).toConfiguration(scopedBundles, emptyMap())

    internal suspend fun storedOptionPayload(packageName: String): PatchProfilePayload {
        val bundles = dao.getOptions(packageName).map { (uid, rows) ->
            val stored = rows.groupBy(Option::patchName).mapValues { (_, options) ->
                options.associate { it.key to it.value }
            }
            PatchProfilePayload.Bundle(uid, emptyList(), stored)
        }
        // Profiles and Room both store serialized options under historical patch keys.
        return PatchProfilePayload(bundles)
    }

    suspend fun saveOptions(packageName: String, options: Options, preserve: Map<Int, Set<String>> = emptyMap()) {
        patchOptionInputManager.updateReferences {
            val keepByGroup = mutableMapOf<Int, Set<String>>()
            dao.updateOptions(options.entries.mapNotNull group@{ (sourceUid, bundlePatchOptions) ->
                // An explicit reset must clear an existing group, not manufacture a saved one.
                val groupId = if (bundlePatchOptions.isEmpty()) {
                    dao.getGroupId(sourceUid, packageName) ?: return@group null
                } else getOrCreateGroup(sourceUid, packageName)

                preserve[sourceUid]?.let { keepByGroup[groupId] = it }
                groupId to bundlePatchOptions.flatMap { (patchName, patchOptions) ->
                    patchOptions.mapNotNull { (key, value) ->
                        val serialized = try {
                            Option.SerializedValue.fromValue(value)
                        } catch (e: Option.SerializationException) {
                            Log.e(tag, "Option $patchName:$key could not be serialized", e)
                            return@mapNotNull null
                        }

                        Option(groupId, patchName, key, serialized)
                    }
                }
            }.toMap(), keepByGroup)
        }
    }

    suspend fun export(bundleUid: Int): SerializedOptions =
        buildMap {
            dao.exportOptions(bundleUid).forEach { (packageName, packageOptions) ->
                val serialized = packageOptions.fold(mutableMapOf<String, MutableMap<String, Option.SerializedValue>>()) { patches, option ->
                    patches.getOrPut(option.patchName, ::mutableMapOf)[option.key] = option.value
                    patches
                }.mapValues { it.value.toMap() }

                if (serialized.isNotEmpty()) {
                    put(packageName, serialized)
                }
            }
        }

    suspend fun import(bundleUid: Int, options: SerializedOptions) {
        patchOptionInputManager.updateReferences {
            dao.resetOptionsForPatchBundle(bundleUid)

            if (options.isNotEmpty()) {
                dao.updateOptions(options.entries.associate { (packageName, packageOptions) ->
                    val groupId = getOrCreateGroup(bundleUid, packageName)
                    groupId to packageOptions.flatMap { (patchName, patchOptions) ->
                        patchOptions.map { (key, value) ->
                            Option(groupId, patchName, key, value)
                        }
                    }
                })
            }
        }

        resetEventsFlow.emit(ResetEvent.Bundle(bundleUid))
    }

    fun getPackagesWithSavedOptions() =
        dao.getPackagesWithOptions().map(Iterable<String>::toSet).distinctUntilChanged()

    suspend fun removeOptionsForPatches(
        packageName: String,
        patchesByBundle: Map<Int, Set<String>>
    ) {
        patchOptionInputManager.updateReferences {
            patchesByBundle.forEach { (bundleUid, patchNames) ->
                if (patchNames.isNotEmpty()) {
                    dao.removeOptionsForPatches(bundleUid, packageName, patchNames.toList())
                }
            }
        }
    }

    suspend fun resetOptionsForPackage(packageName: String) {
        patchOptionInputManager.updateReferences {
            dao.resetOptionsForPackage(packageName)
        }
        resetEventsFlow.emit(ResetEvent.Package(packageName))
    }

    suspend fun resetOptionsForPatchBundle(uid: Int) {
        patchOptionInputManager.updateReferences {
            dao.resetOptionsForPatchBundle(uid)
        }
        resetEventsFlow.emit(ResetEvent.Bundle(uid))
    }

    suspend fun reset() {
        patchOptionInputManager.updateReferences {
            dao.reset()
        }
        resetEventsFlow.emit(ResetEvent.All)
    }

    sealed interface ResetEvent {
        data object All : ResetEvent
        data class Package(val packageName: String) : ResetEvent
        data class Bundle(val bundleUid: Int) : ResetEvent
    }
}

/**
 * A [Map] of package name -> patch name -> option key -> serialized option value.
 */
typealias SerializedOptions = Map<String, Map<String, Map<String, Option.SerializedValue>>>
