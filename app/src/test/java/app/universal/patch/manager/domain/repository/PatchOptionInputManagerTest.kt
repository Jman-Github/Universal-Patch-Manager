package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.BatchInstallPolicy
import app.universal.patch.manager.domain.batch.BatchItemState
import app.universal.patch.manager.domain.batch.BatchResultItemSnapshot
import app.universal.patch.manager.domain.batch.BatchResultSnapshot
import app.universal.patch.manager.domain.batch.retainedBatchSelectionPayloads
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class PatchOptionInputManagerTest {
    @Test
    fun collectsReferencesFromSavedOptionsAndPayloadSnapshots() {
        val directFile = "/data/user/0/app/files/patch-option-inputs/input.png"
        val listFile = "/data/user/0/app/files/patch-option-inputs/list.png"
        val profileFolder = "/data/user/0/app/files/patch-option-inputs/folder"
        val installedFile = "/data/user/0/app/files/patch-option-inputs/installed.ttf"

        val profilePayload = payloadWithValue(profileFolder)
        val installedPayload = payloadWithValue(installedFile)

        val result = collectReferencedPatchOptionInputPaths(
            optionValues = listOf(
                Option.SerializedValue.fromValue(directFile),
                Option.SerializedValue.fromValue(listOf(listFile)),
                Option.SerializedValue.fromValue(42)
            ),
            payloads = listOf(profilePayload, installedPayload)
        )

        assertEquals(setOf(directFile, listFile, profileFolder, installedFile), result)
    }

    @Test
    fun savedBatchOptionsRetainFilesUntilTheLastReferencingResultIsReplaced() {
        val manual = "/managed/manual.png"
        val automatic = "/managed/automatic.png"
        val shared = "/managed/shared.png"
        val replacement = "/managed/replacement.png"
        fun result(scheduled: Boolean, vararg paths: String): String {
            val row = BatchResultItemSnapshot(
                packageName = "example.app", appName = "Example", version = null, versionCode = null,
                state = BatchItemState.FAILED.name, preserveOnAttach = true,
                selectionPayload = payloadWithValue(paths.toList()),
                message = "/managed/not-an-option.png", patchedFilePath = null,
                installOutcome = null, installMessage = null, installedPackageName = null
            )
            return Json.encodeToString(BatchResultSnapshot(
                1L, BatchInstallPolicy.SAVE_ONLY.name, scheduled, listOf(row), manualQueue = !scheduled
            ))
        }
        fun references(userResult: String, autoResult: String) = collectReferencedPatchOptionInputPaths(
            optionValues = emptyList(),
            payloads = retainedBatchSelectionPayloads(Json.Default, listOf(userResult, autoResult))
        )

        val userResult = result(false, manual, shared)
        val autoResult = result(true, automatic, shared)
        assertEquals(setOf(manual, automatic, shared), references(userResult, autoResult))
        val newUserResult = result(false, replacement)
        assertEquals(setOf(replacement, automatic, shared), references(newUserResult, autoResult))
        assertEquals(setOf(replacement), references(newUserResult, result(true, replacement)))
        assertEquals(setOf(automatic, shared), references("not-json", autoResult))
        assertEquals(setOf(manual, shared), references(userResult, ""))
    }

    @Test
    fun collectsStringsFromNestedPendingOptionValues() {
        val result = collectStringValues(
            mapOf(
                "single" to "/managed/single.png",
                "list" to listOf("/managed/first.ttf", "/managed/second.ttf"),
                "array" to arrayOf("/managed/folder")
            )
        )

        assertEquals(
            setOf(
                "/managed/single.png",
                "/managed/first.ttf",
                "/managed/second.ttf",
                "/managed/folder"
            ),
            result
        )
    }

    @Test
    fun pendingOwnershipDoesNotReleaseInheritedInputs() {
        val ownership = PendingPatchOptionInputOwnership(
            inherited = setOf("/managed/inherited"),
            initiallyReferenced = setOf("/managed/inherited", "/managed/new")
        )

        val released = ownership.reconcile(setOf("/managed/inherited"))

        assertEquals(setOf("/managed/new"), released)
        assertEquals(setOf("/managed/inherited"), ownership.releaseAll())
    }

    @Test
    fun pendingOwnershipTransfersOnlyCurrentlyReferencedNewInputs() {
        val ownership = PendingPatchOptionInputOwnership(
            inherited = setOf("/managed/inherited"),
            initiallyReferenced = setOf(
                "/managed/inherited",
                "/managed/current",
                "/managed/history-only"
            )
        )

        val transfer = ownership.transfer(
            setOf("/managed/inherited", "/managed/current")
        )

        assertEquals(setOf("/managed/current"), transfer.transferred)
        assertEquals(setOf("/managed/history-only"), transfer.released)
        assertEquals(
            setOf("/managed/inherited", "/managed/current"),
            ownership.releaseAll()
        )
    }

    @Test
    fun sharedPendingInputRemainsProtectedUntilEveryOwnerReleasesIt() {
        val path = "/managed/shared"
        val counts = mutableMapOf<String, Int>()
        val acquire: (Set<String>) -> Unit = { paths ->
            paths.forEach { ownedPath ->
                counts[ownedPath] = counts.getOrDefault(ownedPath, 0) + 1
            }
        }
        val release: (Set<String>) -> Unit = { paths ->
            paths.forEach { ownedPath ->
                val remaining = counts.getOrDefault(ownedPath, 0) - 1
                if (remaining > 0) counts[ownedPath] = remaining else counts.remove(ownedPath)
            }
        }
        val parent = PendingPatchOptionInputOwnership(
            initiallyReferenced = setOf(path),
            onAcquire = acquire,
            onRelease = release
        )
        val child = PendingPatchOptionInputOwnership(
            inherited = setOf(path),
            initiallyReferenced = setOf(path),
            onAcquire = acquire,
            onRelease = release
        )

        parent.reconcile(emptySet())
        assertEquals(mapOf(path to 1), counts)

        child.releaseAll()
        assertEquals(emptyMap(), counts)
    }

    private fun payloadWithValue(value: Any) = PatchProfilePayload(
        bundles = listOf(
            PatchProfilePayload.Bundle(
                bundleUid = 1,
                patches = listOf("Patch"),
                options = mapOf(
                    "Patch" to mapOf(
                        "option" to Option.SerializedValue.fromValue(value)
                    )
                )
            )
        )
    )
}
