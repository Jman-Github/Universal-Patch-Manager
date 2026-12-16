package app.universal.patch.manager.domain.manager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class GitLabCredentialObservationTest {
    @Test fun readErrorDoesNotEndCredentialObservation() = runBlocking {
        var subscriptions = 0
        val generations = flow<String?> {
            if (++subscriptions == 1) throw IOException("temporary read failure")
            emit(null)
            emit("first")
            emit("first")
            emit("replacement")
            emit(null)
        }.observeGitLabSetting()

        // The first successful read must trigger reconciliation even if the last error emitted null.
        val observed = withTimeout(10_000) { generations.toList() }
        assertEquals(listOf(null, null, "first", "replacement", null), observed)
        assertEquals(2, subscriptions)
    }

    @Test fun singleReadFailsClosedWithoutRetrying() = runBlocking {
        var subscriptions = 0
        val generations = flow<String?> {
            if (++subscriptions == 1) throw IOException("temporary read failure")
            emit("later")
        }.observeGitLabSetting()

        assertNull(generations.first())
        assertEquals(1, subscriptions)
    }

    @Test fun cancellationAndOtherFailuresPropagate() = runBlocking {
        for (failure in listOf(CancellationException("cancelled"), IllegalStateException("broken store"))) {
            val generations = flow<String?> { throw failure }.observeGitLabSetting()
            assertSame(failure, runCatching { generations.first() }.exceptionOrNull())
        }
    }
}
