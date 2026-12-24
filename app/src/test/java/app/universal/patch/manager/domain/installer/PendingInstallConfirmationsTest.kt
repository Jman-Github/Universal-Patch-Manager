package app.universal.patch.manager.domain.installer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PendingInstallConfirmationsTest {
    private class Session {
        val registry = PendingInstallConfirmations()
        val delayed = mutableListOf<() -> Unit>()
        lateinit var finish: (Boolean) -> Unit
        var unregisters = 0
        val monitor = InstallConfirmationMonitor(registry, 42, "target", watch = {
            finish = it
            AutoCloseable { unregisters++ }
        }, afterStatusGrace = { delayed += it })
    }

    @Test
    fun `install activity retires stale actions but keeps completion and later requests`() {
        val s = Session()
        val results = mutableListOf<Boolean>()
        s.monitor.start { results += it }
        s.monitor.retirePrompt()
        var opens = 0
        s.monitor.show({ opens++ }, { error("stale cancellation") }, { throw it })
        val old = s.registry.pending.value.getValue(42)
        s.monitor.retirePrompt()
        assertTrue(s.registry.pending.value.isEmpty())
        old.open()
        old.cancel()
        assertEquals(1, opens)
        assertEquals(0, s.unregisters)
        assertTrue(results.isEmpty())

        s.monitor.show({ opens++ }, { error("unexpected cancellation") }, { throw it })
        s.registry.reopen(s.registry.pending.value.getValue(42))
        assertEquals(3, opens)
        s.finish(true)
        s.delayed.single().invoke()
        assertEquals(listOf(true), results)
        assertTrue(s.registry.pending.value.isEmpty())
        assertEquals(1, s.unregisters)
    }

    @Test
    fun `callback-only completion works even before any confirmation intent`() {
        val s = Session()
        val results = mutableListOf<Boolean>()
        s.monitor.start { results += it }
        s.finish(true)
        s.finish(false)
        s.monitor.show({ error("late open") }, { error("unexpected cancel") }, { throw it })
        assertTrue(s.registry.pending.value.isEmpty())
        assertTrue(results.isEmpty())
        s.delayed.single().invoke()
        assertEquals(listOf(true), results)
        assertEquals(1, s.unregisters)
    }

    @Test
    fun `detailed result supersedes queued callback and stale prompt actions`() {
        val s = Session()
        var opens = 0
        s.monitor.start { error("detailed status already delivered") }
        s.monitor.show({ opens++ }, { error("late cancel") }, { throw it })
        val prompt = s.registry.pending.value.getValue(42)
        s.finish(false)
        assertTrue(s.registry.pending.value.isEmpty())
        s.monitor.close()
        // Model an action that passed the registry check just before close.
        prompt.open()
        prompt.cancel()
        s.delayed.single().invoke()
        assertEquals(1, opens)
        assertEquals(1, s.unregisters)
    }

    @Test
    fun `reopen failure releases ownership exactly once`() {
        val s = Session()
        var opens = 0
        var errors = 0
        s.monitor.start { error("unexpected callback") }
        s.monitor.show({ if (++opens == 2) error("installer unavailable") }, {}, { errors++ })
        val prompt = s.registry.pending.value.getValue(42)
        s.registry.reopen(prompt)
        s.registry.reopen(prompt)
        s.monitor.close()
        assertTrue(s.registry.pending.value.isEmpty())
        assertEquals(2, opens)
        assertEquals(1, errors)
        assertEquals(1, s.unregisters)
    }

    @Test
    fun `a hidden prompt reopens the existing session and cancel abandons it once`() {
        val registry = PendingInstallConfirmations()
        val actions = mutableListOf<String>()
        val prompt = PendingInstallConfirmations.Prompt(15, "app.one", { actions += "open:15" }, { actions += "abandon:15" })
        registry.offer(prompt)
        registry.reopen(prompt)
        registry.reopen(prompt)
        assertEquals(listOf(prompt), registry.pending.value.values.toList())
        registry.cancel(prompt)
        registry.cancel(prompt)
        registry.reopen(prompt)
        assertEquals(listOf("open:15", "open:15", "abandon:15"), actions)
        assertTrue(registry.pending.value.isEmpty())
    }

    @Test
    fun `terminal and superseded prompts cannot operate on another install`() {
        val registry = PendingInstallConfirmations()
        fun stale(id: Int) = PendingInstallConfirmations.Prompt(id, null, { error("stale open") }, { error("stale abandon") })
        val finished = stale(10)
        val replaced = stale(11)
        var opens = 0
        val current = PendingInstallConfirmations.Prompt(11, "app.two", { opens++ }, {})
        registry.offer(finished)
        registry.offer(replaced)
        registry.offer(current)
        registry.clear(finished)
        registry.clear(replaced)
        for (old in listOf(finished, replaced)) {
            registry.reopen(old)
            registry.cancel(old)
        }
        registry.reopen(current)
        assertEquals(1, opens)
        assertEquals(listOf(current), registry.pending.value.values.toList())
        registry.clear(current)
        registry.reopen(current)
        assertEquals(1, opens)
    }
}
