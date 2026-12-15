package app.universal.patch.manager.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ManagerUpdateChannelTest {
    @Test fun slowOldReleaseCannotRestoreBannerAfterSwitchToUpToDate() = runBlocking {
        withTimeout(5_000) {
            val channel = MutableStateFlow(true)
            val started = CompletableDeferred<Unit>()
            val releaseOld = CompletableDeferred<Unit>()
            val oldFinished = CompletableDeferred<Unit>()
            val published = Channel<String?>(Channel.UNLIMITED)
            var banner: String? = "old banner"
            val observer = launch {
                observeManagerUpdateChannel(channel, MutableStateFlow(true), { banner = null }, { pre ->
                    if (pre) {
                        started.complete(Unit)
                        // Model a client that finishes the old HTTP call despite cancellation.
                        withContext(NonCancellable) {
                            releaseOld.await()
                            oldFinished.complete(Unit)
                        }
                        "obsolete prerelease"
                    } else {
                        assertNull(banner)
                        null
                    }
                }) { result -> banner = result; published.send(result) }
            }
            try {
                started.await()
                channel.value = false
                assertNull(published.receive()) // The new channel did not wait for the old one.
                releaseOld.complete(Unit)
                oldFinished.await()
                assertNull(banner)
                assertTrue(published.tryReceive().isFailure)
            } finally {
                releaseOld.complete(Unit)
                observer.cancelAndJoin()
            }
        }
    }

    @Test fun disabledAutomaticChecksSkipStartupButNotAnExplicitChannelChange() = runBlocking {
        withTimeout(5_000) {
            val channel = MutableStateFlow(false)
            val started = CompletableDeferred<Unit>()
            val published = Channel<String>(Channel.UNLIMITED)
            val checked = mutableListOf<Boolean>()
            val observer = launch {
                observeManagerUpdateChannel(channel, MutableStateFlow(false), { started.complete(Unit) }, {
                    checked += it
                    if (it) "prerelease" else "stable"
                }) { published.send(it) }
            }
            try {
                started.await()
                assertTrue(checked.isEmpty())
                channel.value = true
                assertEquals("prerelease", published.receive())
                channel.value = false
                assertEquals("stable", published.receive())
                assertEquals(listOf(true, false), checked)
            } finally {
                observer.cancelAndJoin()
            }
        }
    }
}
