package app.universal.patch.manager.patcher.worker

import app.universal.patch.manager.data.platform.patchedSelectionFile
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import java.io.File
import kotlinx.serialization.json.Json

// Keep provenance alongside the output so it survives screen recreation and delayed saves.
internal fun File.readPatchedSelection(): PatchProfilePayload? = runCatching {
    Json.decodeFromString<PatchProfilePayload>(patchedSelectionFile().readText())
        .withPatchTimeIfMissing(lastModified())
}.getOrNull()

internal fun PatchProfilePayload.forOutputWithoutRevisionRecord(output: File): PatchProfilePayload =
    copy(
        bundles = bundles.map(PatchProfilePayload.Bundle::withoutRevision),
        patchedAt = output.lastModified().takeIf { it > 0L }
    )

internal fun File.writePatchedSelection(selection: PatchProfilePayload) {
    patchedSelectionFile().writeText(Json.encodeToString(selection))
}
