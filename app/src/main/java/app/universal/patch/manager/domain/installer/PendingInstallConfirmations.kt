package app.universal.patch.manager.domain.installer

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** In-memory capabilities for exactly the Android sessions still waiting on their own prompt. */
internal class PendingInstallConfirmations {
    class Prompt(val id: Int, val packageName: String?, internal val open: () -> Unit, internal val cancel: () -> Unit)

    private val entries = MutableStateFlow(emptyMap<Int, Prompt>())
    val pending = entries.asStateFlow()

    fun offer(prompt: Prompt) = entries.update { it + (prompt.id to prompt) }
    fun clear(prompt: Prompt) = entries.update {
        if (it[prompt.id] === prompt) it - prompt.id else it
    }

    fun reopen(prompt: Prompt) {
        if (entries.value[prompt.id] === prompt) prompt.open()
    }

    fun cancel(prompt: Prompt) {
        // A recomposition or a late click must not cancel a newer request.
        while (true) {
            val snapshot = entries.value
            if (snapshot[prompt.id] !== prompt) return
            if (entries.compareAndSet(snapshot, snapshot - prompt.id)) break
        }
        prompt.cancel()
    }
}

/** Observe from before commit: a finished callback does not require a pending-action broadcast. */
internal fun watchInstallConfirmation(
    app: Application,
    registry: PendingInstallConfirmations,
    sessionId: Int,
    packageName: String?,
    onProgress: (Float) -> Unit
): InstallConfirmationMonitor {
    val installer = app.packageManager.packageInstaller
    val handler = Handler(Looper.getMainLooper())
    return InstallConfirmationMonitor(registry, sessionId, packageName, watch = { finished ->
        val callback = object : PackageInstaller.SessionCallback() {
            override fun onFinished(id: Int, success: Boolean) {
                if (id == sessionId) finished(success)
            }
            private var lastProgress: Float? = null

            override fun onProgressChanged(id: Int, progress: Float) {
                if (id != sessionId) return
                // The first sample can be queued staging progress, not a new install step.
                val previous = lastProgress
                lastProgress = progress
                if (previous != null && progress > previous) retirePrompt()
                onProgress(progress)
            }

            override fun onActiveChanged(id: Int, active: Boolean) {
                // Opening the writer also activates the session, before there is a prompt.
                if (id == sessionId && active) retirePrompt()
            }
            override fun onCreated(id: Int) = Unit
            override fun onBadgingChanged(id: Int) = Unit
        }
        installer.registerSessionCallback(callback, handler)
        AutoCloseable { installer.unregisterSessionCallback(callback) }
    }, afterStatusGrace = { action -> handler.postDelayed({ action() }, 1500L) })
}

internal fun Intent.launchInstallConfirmation(app: Application) {
    app.startActivity(addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

internal class InstallConfirmationMonitor(
    private val registry: PendingInstallConfirmations,
    private val sessionId: Int,
    private val packageName: String?,
    private val watch: InstallConfirmationMonitor.((Boolean) -> Unit) -> AutoCloseable,
    private val afterStatusGrace: (() -> Unit) -> Unit
) : AutoCloseable {
    private var subscription: AutoCloseable? = null
    private var current: PendingInstallConfirmations.Prompt? = null
    private var closed = false
    private var finished = false

    @Synchronized
    fun start(onMissingStatus: (Boolean) -> Unit) {
        if (closed) return
        check(subscription == null)
        subscription = watch(this) { success -> sessionFinished(success, onMissingStatus) }
    }

    // Invalidate both the visible actions and clicks already dispatched by Compose.
    // Only a terminal result can release the callback subscription.
    @Synchronized
    fun retirePrompt() {
        current?.let(registry::clear)
        current = null
    }

    @Synchronized
    private fun sessionFinished(success: Boolean, onMissingStatus: (Boolean) -> Unit) {
        if (closed || finished) return
        finished = true
        current?.let(registry::clear)
        // Prefer the broadcast's detailed status when both channels deliver it.
        afterStatusGrace {
            synchronized(this) {
                if (!closed) {
                    close()
                    onMissingStatus(success)
                }
            }
        }
    }

    @Synchronized
    fun show(open: () -> Unit, onCancel: () -> Unit, onError: (Exception) -> Unit, onShown: () -> Unit = {}) {
        if (closed || finished) return
        lateinit var prompt: PendingInstallConfirmations.Prompt
        fun ifCurrent(action: () -> Unit) {
            synchronized(this) { if (!closed && !finished && current === prompt) action() }
        }
        fun openOrFail() {
            try { open() } catch (error: Exception) {
                close()
                onError(error)
            }
        }
        prompt = PendingInstallConfirmations.Prompt(sessionId, packageName,
            open = { ifCurrent(::openOrFail) },
            cancel = { ifCurrent { close(); onCancel() } })
        current = prompt
        registry.offer(prompt)
        try {
            open()
            onShown()
        } catch (error: Exception) {
            close()
            onError(error)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        current?.let(registry::clear)
        current = null
        runCatching { subscription?.close() }
        subscription = null
    }
}
