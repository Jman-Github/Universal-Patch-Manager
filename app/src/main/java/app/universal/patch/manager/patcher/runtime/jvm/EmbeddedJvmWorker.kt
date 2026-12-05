/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */
package app.universal.patch.manager.patcher.runtime.jvm

// Adapted from Morphe PR #1474. See third-party/NOTICE.txt.
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.OsConstants.EINPROGRESS
import android.util.Log
import app.universal.patch.manager.patcher.host.RuntimeProtocol
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.thread

/** Owns one JVM process and reaps it on the thread that spawned it. */
internal class EmbeddedJvmWorker(
    private val launch: JvmLaunch,
    private val managedByService: Boolean = false,
) : Closeable {
    private val launchStarted = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    private val exited = CompletableDeferred<Unit>()

    fun start(requestFile: String, events: ParcelFileDescriptor, onExit: (Int?) -> Unit = {}): Int {
        if (!launchStarted.compareAndSet(false, true)) throw CancellationException("JVM worker already closed or started")
        val eventSink = try {
            ParcelFileDescriptor.dup(events.fileDescriptor)
        } catch (error: Throwable) {
            exited.complete(Unit)
            throw error
        }
        val (output, outputSink) = try {
            ParcelFileDescriptor.createPipe()
        } catch (error: Throwable) {
            runCatching { eventSink.close() }
            exited.complete(Unit)
            throw error
        }
        val started = CompletableFuture<Int>()
        try {
            val tail = ArrayDeque<String>()
            val reader = thread(isDaemon = true, name = "PatcherJvmOutput") {
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            val text = line.takeLast(MAX_OUTPUT_CHARS)
                            Log.i(TAG, text)
                            synchronized(tail) {
                                if (tail.size == MAX_OUTPUT_LINES) tail.removeFirst()
                                tail.addLast(text)
                            }
                        }
                    }
                }
            }
            thread(isDaemon = true, name = "PatcherJvm") {
                var status: Int? = null
                try {
                    val pid = try {
                        outputSink.use { sink ->
                            if (cancelled.get()) return@use 0
                            val command = launch.command + launch.options +
                                listOf(launch.mainClass, requestFile, "/proc/self/fd/${eventSink.fd}", launch.entryClass)
                            EmbeddedJvm.spawn(command, eventSink.fd, sink.fd, requireNotNull(launch.jvmLibraryDirectory))
                        }
                    } catch (error: Throwable) {
                        writeEvent(eventSink, "startup_failed", mapOf("error" to (error.message ?: error.javaClass.simpleName)))
                        return@thread
                    }
                    if (pid <= 0) {
                        if (!cancelled.get()) {
                            writeEvent(eventSink, "startup_failed", mapOf("error" to "Could not fork the JVM (errno ${-pid})"))
                        }
                        return@thread
                    }
                    started.complete(pid)

                    status = if (managedByService) EmbeddedJvm.waitProcess(pid) else waitForChild(pid)
                    reader.join(1000)
                    val diagnostics = synchronized(tail) { tail.toList() }
                    writeEvent(eventSink, "jvm_ended", mapOf("status" to status, "output" to diagnostics))
                } finally {
                    runCatching { eventSink.close() }
                    started.complete(0)
                    exited.complete(Unit)
                    onExit(status)
                }
            }
        } catch (error: Throwable) {
            runCatching { outputSink.close() }
            runCatching { output.close() }
            runCatching { eventSink.close() }
            exited.complete(Unit)
            throw error
        }
        return started.join()
    }

    private fun waitForChild(pid: Int): Int {
        while (true) {
            // Only this thread can reap this PID, so cancellation cannot signal a reused PID.
            if (cancelled.get()) {
                Process.killProcess(pid)
                return EmbeddedJvm.waitProcess(pid)
            }
            val status = EmbeddedJvm.waitProcess(pid, noHang = true)
            if (status != -EINPROGRESS) return status
            SystemClock.sleep(100)
        }
    }

    suspend fun awaitExit() = exited.await()

    override fun close() {
        cancelled.set(true)
        if (launchStarted.compareAndSet(false, true)) exited.complete(Unit)
    }

    private fun writeEvent(events: ParcelFileDescriptor, type: String, values: Map<String, Any?>) {
        // The manager can close its end after cancellation or after reading "finished".
        runCatching {
            ParcelFileDescriptor.AutoCloseOutputStream(events).bufferedWriter().use {
                it.write(RuntimeProtocol.encode(values + ("type" to type)).toString())
                it.newLine()
            }
        }
    }

    private companion object {
        const val TAG = "EmbeddedJvm"
        const val MAX_OUTPUT_LINES = 30
        const val MAX_OUTPUT_CHARS = 4096
    }
}
