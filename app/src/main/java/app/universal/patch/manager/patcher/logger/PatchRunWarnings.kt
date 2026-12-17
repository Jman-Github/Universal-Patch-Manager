package app.universal.patch.manager.patcher.logger

import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.StepId
import kotlinx.serialization.Serializable

/** Counts include warnings whose detail aged out of the bounded report. */
@Serializable
data class PatchRunWarnings(val count: Int = 0, val details: List<String> = emptyList()) {
    fun withinBudget(characters: Int): PatchRunWarnings {
        var remaining = characters.coerceAtLeast(0)
        val retained = details.asReversed().mapNotNull { line ->
            if (remaining == 0) return@mapNotNull null
            line.take(remaining).also { remaining -= it.length }
        }.asReversed()
        return copy(details = retained)
    }
}

/** One instance per worker; never derives a result from the UI log, which may be filtered or trimmed. */
internal class PatchWarningCollector(private val reseam: Boolean) {
    private data class Detail(val reference: String?, val text: String)
    private val recent = ArrayDeque<Detail>()
    // Prepared-input warnings survive a patch replay, even if the discarded pass filled recent.
    private val inputDetails = ArrayDeque<Detail>()
    private val counts = mutableMapOf<String?, Int>()
    private val imageDiagnostics = linkedSetOf<Pair<Int, String>>()
    private var applying = false
    private var sawApplyMarker = false
    private var preparingSplit = false
    private var finished = false

    // The decoded-resource scanner can log from a different coroutine than patch progress.
    @Synchronized
    fun progress(event: ProgressEvent) {
        // The regular path publishes structured progress. ReVanced deliberately suppresses
        // duplicate progress on its AAPT fallback, so also recognize its logged write boundary.
        when {
            event is ProgressEvent.Started && !reseam && event.stepId == StepId.PrepareSplitApk -> {
                resetRuntime()
                preparingSplit = true
            }
            event is ProgressEvent.Started && event.stepId == StepId.LoadPatches -> {
                // Automatic split preparation (and its OBB warnings) precedes LoadPatches.
                // A plain APK starts directly at LoadPatches; a new split starts at PrepareSplitApk.
                if (!preparingSplit) resetRuntime()
                preparingSplit = false
            }
            event is ProgressEvent.Started && event.stepId is StepId.ExecutePatch -> applying = true
            event is ProgressEvent.Completed && event.stepId == StepId.ExecutePatches -> applying = false
            event is ProgressEvent.Started && event.stepId == StepId.WriteAPK -> applying = false
            event is ProgressEvent.Completed && event.stepId == StepId.WriteAPK -> finished = true
        }
    }

    private fun resetRuntime() {
        recent.clear()
        inputDetails.clear()
        counts.clear()
        imageDiagnostics.clear()
        applying = false
        sawApplyMarker = false
        finished = false
    }

    private fun resetPatchPass() {
        // The same prepared input is reused for a framework or AAPT replay.
        recent.clear()
        recent.addAll(inputDetails)
        counts.keys.retainAll(setOf(INPUT_WARNING))
        imageDiagnostics.clear()
        applying = false
        sawApplyMarker = false
    }

    @Synchronized
    fun log(level: LogLevel, message: String) {
        if (finished) return // ART may forward raw stderr after the runtime itself has finished.
        if (!reseam && ((level == LogLevel.WARN && message.startsWith(FRAMEWORK_RETRY)) ||
                    (level == LogLevel.INFO && message.startsWith("AAPT2 fallback: true (")))) {
            // Recovery can start before the first applying marker (e.g. merging integrations).
            // Cache cleanup messages and warnings from the discarded pass are not patch results.
            resetPatchPass()
            return
        }
        if (!reseam && level == LogLevel.INFO) {
            when (message) {
                // Morphe and both ReVanced engines emit this on *each* patch pass, including
                // framework-cache recovery and the hidden AAPT fallback. Start with a clean slate.
                "Applying patches..." -> {
                    if (sawApplyMarker) resetPatchPass()
                    sawApplyMarker = true
                    applying = true
                }
                "Writing patched files..." -> applying = false
            }
            return
        }
        if (level != LogLevel.WARN || message.isBlank()) return
        val ref = if (reseam) {
            // Reseam's existing callback identifies each SDK patch in its log and reports
            // partial rollback: keep unrelated patches, even ones with the same display name.
            if (message.startsWith(RESEAM_REVERTED)) {
                val reverted = message.removePrefix(RESEAM_REVERTED).split(", ").toSet()
                reverted.forEach(counts::remove)
                recent.removeAll { it.reference in reverted }
                return
            }
            if (!message.startsWith('[')) return
            val end = message.indexOf("] ")
            if (end <= 1) return
            message.substring(1, end)
        } else when {
            // These runtime notices describe changes to the produced app, not launcher or
            // compiler chatter. ReVanced sanitizes the input once, then validates decoded
            // resources per pass (during apply on v22, but during write on v21).
            message.startsWith("Patching without the OBB files of ") ||
                message.startsWith("Failed to sanitize mislabeled image resources in ") ||
                INPUT_RESOURCE_WARNING.containsMatchIn(message) -> INPUT_WARNING
            // ReVanced v22 rescans unchanged files during patching and again before writing.
            DECODED_IMAGE_ISSUE.containsMatchIn(message) -> {
                val key = message.hashCode() to message.take(MAX_DETAIL_LENGTH)
                if (!imageDiagnostics.add(key)) return
                if (imageDiagnostics.size > MAX_DETAILS) imageDiagnostics.remove(imageDiagnostics.first())
                null
            }
            message.startsWith("Added placeholder drawables: ") || OUTPUT_RESOURCE_WARNING.containsMatchIn(message) -> null
            applying && !isStallDiagnostic(message) -> null
            else -> return
        }
        counts[ref] = (counts[ref] ?: 0) + 1
        val detail = Detail(ref, if (message.length <= MAX_DETAIL_LENGTH) message else message.take(MAX_DETAIL_LENGTH - 1) + "…")
        if (!reseam && ref == INPUT_WARNING) inputDetails.retainDetail(detail)
        recent.retainDetail(detail)
    }

    private fun ArrayDeque<Detail>.retainDetail(detail: Detail) {
        if (size == MAX_DETAILS) removeFirst()
        addLast(detail)
    }

    private fun isStallDiagnostic(message: String): Boolean =
        (message.startsWith("No progress for ") && message.endsWith(", taking the stacks of all threads")) ||
            message.startsWith("Threads, heap=") || message.startsWith("Could not collect thread stacks: ")

    @Synchronized
    fun snapshot() = PatchRunWarnings(counts.values.sum(), recent.map { it.text })

    private companion object {
        const val INPUT_WARNING = "input"
        const val FRAMEWORK_RETRY = "Framework decode failed, clearing framework cache and retrying once: "
        const val RESEAM_REVERTED = "Reseam reverted patches and will run them again: "
        val INPUT_RESOURCE_WARNING = Regex(
            """^(?:Sanitized [0-9]+ mislabeled image resource\(s\) before patching|""" +
                """Skipped [0-9]+ (?:additional )?mislabeled image resource rename\(s\) due to entry name collisions):"""
        )
        val OUTPUT_RESOURCE_WARNING = Regex(
            """^(?:Removed [0-9]+ unsupported decoded manifest entr(?:y|ies)\b|""" +
                """Normalized [0-9]+ decimal manifest resource reference\(s\) in |""" +
                """Sanitized [0-9]+ decoded image resource\(s\) before resource compile)"""
        )
        val DECODED_IMAGE_ISSUE = Regex(
            """^(?:Skipped [0-9]+ decoded image resource rename\(s\) due to collisions|""" +
                """Detected [0-9]+ decoded image resource\(s\) with (?:unsupported actual formats|unrecognized signatures))"""
        )
        const val MAX_DETAILS = 128
        const val MAX_DETAIL_LENGTH = 2_000
    }
}
