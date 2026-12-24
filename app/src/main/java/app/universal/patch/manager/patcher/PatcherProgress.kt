package app.universal.patch.manager.patcher

import android.os.Parcelable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize

internal const val WRITE_APK_DEX_GROUP_TITLE = "Compiling DEX files"

internal fun isDexCompileGroupTitle(title: String): Boolean =
    title.equals(WRITE_APK_DEX_GROUP_TITLE, ignoreCase = true) ||
        title.startsWith("$WRITE_APK_DEX_GROUP_TITLE:", ignoreCase = true) ||
        title.equals("Compiling patched dex files", ignoreCase = true) ||
        title.startsWith("Compiling patched dex files (mode:", ignoreCase = true)

@Parcelize
sealed class ProgressEvent : Parcelable {
    abstract val stepId: StepId?

    data class Started(
        override val stepId: StepId,
        val subSteps: List<String>? = null,
    ) : ProgressEvent()

    data class Progress(
        override val stepId: StepId,
        val current: Long? = null,
        val total: Long? = null,
        val message: String? = null,
        val subSteps: List<String>? = null,
    ) : ProgressEvent()

    data class Completed(
        override val stepId: StepId,
    ) : ProgressEvent()

    data class Failed(
        override val stepId: StepId?,
        val error: RemoteError,
    ) : ProgressEvent()
}

@Parcelize
data class ProgressEventParcel(val event: ProgressEvent) : Parcelable

fun ProgressEventParcel.toEvent(): ProgressEvent = event
fun ProgressEvent.toParcel(): ProgressEventParcel = ProgressEventParcel(this)

@Parcelize
sealed class StepId : Parcelable {
    data object DownloadAPK : StepId()
    data object LoadPatches : StepId()
    data object PrepareSplitApk : StepId()
    data object ReadAPK : StepId()
    data object ExecutePatches : StepId()
    data class ExecutePatch(val index: Int) : StepId()
    data object WriteAPK : StepId()
    data object SignAPK : StepId()
}

@Parcelize
data class RemoteError(
    val type: String,
    val message: String?,
    val stackTrace: String,
) : Parcelable

internal fun ProgressEvent.fatalFailureOrNull(): RemoteError? {
    val failure = this as? ProgressEvent.Failed ?: return null
    // ExecutePatch failures can be provisional while framework recovery retries the patch set.
    // Terminal patch failures are emitted again by the enclosing ExecutePatches step.
    if (failure.stepId is StepId.ExecutePatch) return null
    return failure.error
}

internal fun RemoteError.failureDetail(): String =
    stackTrace.trim().takeIf(String::isNotBlank)
        ?: buildString {
            append(type)
            message?.takeIf(String::isNotBlank)?.let { append(": ").append(it) }
        }

private const val OOM_FAILURE_MESSAGE = "Patching ran out of memory"

fun Throwable.toSafeStackTraceString(): String {
    if (this is OutOfMemoryError) {
        val summary = message?.takeIf { it.isNotBlank() } ?: OOM_FAILURE_MESSAGE
        return "${this::class.java.name}: $summary"
    }
    return this.stackTraceToString()
}

fun Exception.toRemoteError() = RemoteError(
    type = this::class.java.name,
    message = this.message,
    stackTrace = this.stackTraceToString(),
)

fun Throwable.toRemoteError() = RemoteError(
    type = this::class.java.name,
    message = this.message,
    stackTrace = this.stackTraceToString(),
)

fun Throwable.toSafeRemoteError() = RemoteError(
    type = this::class.java.name,
    message = this.message ?: if (this is OutOfMemoryError) OOM_FAILURE_MESSAGE else null,
    stackTrace = this.toSafeStackTraceString(),
)

inline fun <T> runStep(
    stepId: StepId,
    onEvent: (ProgressEvent) -> Unit,
    checkCancelled: () -> Unit = {},
    startedSubSteps: List<String>? = null,
    block: () -> T,
): T = try {
    checkCancelled()
    onEvent(ProgressEvent.Started(stepId, startedSubSteps))
    checkCancelled()
    val value = block()
    checkCancelled()
    onEvent(ProgressEvent.Completed(stepId))
    value
} catch (error: Throwable) {
    if (error is CancellationException) throw error
    onEvent(ProgressEvent.Failed(stepId, error.toSafeRemoteError()))
    throw error
}

suspend fun <T> runCancellableBlockingIo(
    checkCancelled: () -> Unit = {},
    block: () -> T,
): T = withContext(Dispatchers.IO) {
    currentCoroutineContext().ensureActive()
    checkCancelled()
    val executor = Executors.newSingleThreadExecutor()
    val future = executor.submit<T> { block() }
    try {
        var outcome: Result<T>? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            checkCancelled()
            try {
                outcome = Result.success(future.get(50, TimeUnit.MILLISECONDS))
            } catch (_: TimeoutException) {
            } catch (error: ExecutionException) {
                val cause = error.cause ?: error
                if (cause is CancellationException) throw cause
                throw cause
            }
        }
        outcome.getOrThrow()
    } catch (error: CancellationException) {
        future.cancel(true)
        throw error
    } finally {
        future.cancel(true)
        executor.shutdownNow()
        // A canceled Future can be done while its task still writes files. Wait for the task itself.
        withContext(kotlinx.coroutines.NonCancellable) {
            while (!executor.awaitTermination(100, TimeUnit.MILLISECONDS)) { /* wait for cleanup */ }
        }
    }
}
