package org.tgbackup.app.tg

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.tgbackup.app.engine.LogBus
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountManagerRefreshTest {
    private fun manager(dir: File = Files.createTempDirectory("refresh").toFile()): AccountManager =
        AccountManager(dir, LogBus(dir))

    @Test
    fun runRefreshOfUnknownAccountFinishesSkipped() = runBlocking {
        val m = manager()
        assertEquals(listOf("zz"), m.beginRefresh(listOf("zz")))
        withTimeout(5_000) { m.runRefresh(listOf("zz"), "בדיקה") }
        assertFalse(m.gate.inProgress("zz"))
        assertFalse(m.gate.isStuck("zz"))
    }

    @Test
    fun runRefreshReturnsResultPerId() = runBlocking {
        val m = manager()
        assertEquals(listOf("zz"), m.beginRefresh(listOf("zz")))
        val r = withTimeout(5_000) { m.runRefresh(listOf("zz"), "x") }
        assertEquals(mapOf("zz" to RefreshResult.Skipped), r)
    }

    @Test
    fun throwingOnStepDoesNotBreakRefresh() = runBlocking {
        val m = manager()
        assertEquals(listOf("zz"), m.beginRefresh(listOf("zz")))
        val r = withTimeout(5_000) { m.runRefresh(listOf("zz"), "x", onStep = { error("boom") }) }
        assertEquals(mapOf("zz" to RefreshResult.Skipped), r)
        assertFalse(m.gate.inProgress("zz"))
        // onStep is not reached for an unknown account, so safeStep is checked directly.
        var after = false
        m.safeStep { error("boom") }
        m.safeStep { after = true }
        assertTrue(after)
    }

    @Test
    fun runRefreshSkipsBusyAccount() = runBlocking {
        val dir = Files.createTempDirectory("refresh").toFile()
        val log = LogBus(dir)
        val m = AccountManager(dir, log)
        assertEquals(listOf("a", "b"), m.beginRefresh(listOf("a", "b")))
        val asked = mutableListOf<String>()
        withTimeout(5_000) { m.runRefresh(listOf("a", "b"), "בדיקה", isBusy = { asked.add(it); it == "a" }) }
        // Asked for each account when its turn came (under the mutex, before anything is closed).
        assertEquals(listOf("a", "b"), asked)
        assertFalse(m.gate.inProgress("a"))
        assertFalse(m.gate.inProgress("b"))
        assertFalse(m.gate.isStuck("a"))
        val skips = log.entries.value.filter { "דילוג על רענון — משימה התחילה להשתמש בחשבון" in it.msg }.map { it.msg }
        assertEquals(listOf("[a] 🔄 דילוג על רענון — משימה התחילה להשתמש בחשבון"), skips)
    }

    @Test
    fun shutdownFlagIsSetByBeginShutdown() {
        val m = manager()
        assertFalse(m.shuttingDown)
        m.beginShutdown()
        assertTrue(m.shuttingDown)
    }

    @Test
    fun awaitIdleWithoutRefreshReturnsAtOnce() = runBlocking {
        val m = manager()
        withTimeout(200) { m.awaitIdle(listOf("a")) }
    }

    @Test
    fun secondBeginWhileOpenIsRefused() {
        val m = manager()
        assertEquals(listOf("a"), m.beginRefresh(listOf("a")))
        assertEquals(listOf("b"), m.beginRefresh(listOf("a", "b")))
    }

    @Test
    fun stuckAccountIsLeftAloneByPurge() = runBlocking {
        val root: File = Files.createTempDirectory("refresh").toFile()
        val m = manager(root)
        m.gate.begin("a")
        m.gate.finish("a", RefreshResult.Stuck)
        val dir = File(root, "tdlib/a").apply { mkdirs() }
        val file = File(dir, "db.sqlite").apply { writeText("x") }
        m.purge("a")
        assertTrue(dir.exists())
        assertTrue(file.exists())
    }

    @Test
    fun aCancelledCallerStopsAfterTheAccountInHand() = runBlocking {
        val m = manager()
        assertEquals(listOf("a", "b", "c"), m.beginRefresh(listOf("a", "b", "c")))
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        var caller: kotlinx.coroutines.Job? = null
        caller = launch {
            m.runRefresh(listOf("a", "b", "c"), "x", isBusy = { asked.add(it); caller?.cancel(); true })
        }
        withTimeout(5_000) { caller.join() }
        assertEquals(listOf("a"), asked.toList())
        for (id in listOf("a", "b", "c")) {
            assertFalse(m.gate.inProgress(id), id)
            assertFalse(m.gate.isStuck(id), id)
        }
    }

    @Test
    fun aCallerCancelledWhileWaitingForTheMutexReturnsAtOnce() = runBlocking {
        val m = manager()
        // Another refresh holds the mutex (one for all accounts).
        m.mutex.lock()
        try {
            assertEquals(listOf("a", "b"), m.beginRefresh(listOf("a", "b")))
            val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
            val got = kotlinx.coroutines.CompletableDeferred<Map<String, RefreshResult>>()
            val caller = launch(kotlinx.coroutines.Dispatchers.Default) {
                got.complete(m.runRefresh(listOf("a", "b"), "x", isBusy = { asked.add(it); false }))
            }
            kotlinx.coroutines.delay(200) // the caller waits for the mutex
            assertTrue(m.gate.inProgress("a"))
            caller.cancel()
            withTimeout(2_000) { caller.join() }
            assertEquals(mapOf("a" to RefreshResult.Skipped, "b" to RefreshResult.Skipped), got.await())
            assertTrue(asked.isEmpty(), "no account was refreshed after the stop")
            for (id in listOf("a", "b")) {
                assertFalse(m.gate.inProgress(id), id)
                assertFalse(m.gate.isStuck(id), id)
            }
        } finally {
            m.mutex.unlock()
        }
        assertFalse(m.mutex.isLocked, "the cancelled caller never took the mutex")
    }

    @Test
    fun maintenanceSkipsBusyAccounts() = runBlocking {
        val m = manager()
        // A busy account and an unknown one: no idle refresh is begun.
        m.maintenanceTick(isBusy = { true }, now = 100_000_000L, ids = listOf("a"))
        m.maintenanceTick(isBusy = { false }, now = 100_000_000L, ids = listOf("zz"))
        assertEquals(0, m.idleRefreshStarts.get())
        assertFalse(m.gate.inProgress("a"))
        assertFalse(m.gate.inProgress("zz"))
    }

    @Test
    fun maintenanceSurvivesAnError() = runBlocking {
        val root: File = Files.createTempDirectory("refresh").toFile()
        val m = manager(root)
        val old = File(root, "tdlib/a/db-reset-1000").apply { mkdirs() }
        val asked = mutableListOf<String>()
        withTimeout(5_000) {
            m.maintenanceTick(
                isBusy = { asked.add(it); if (it == "a") error("boom") else true },
                now = 1000 + DbReset.BACKUP_KEEP_MS + 1,
                ids = listOf("a", "b"),
            )
        }
        assertEquals(listOf("a", "b"), asked, "an error on one account does not stop the round")
        assertFalse(old.exists(), "old backups are purged at the end of the round")
        assertEquals(0, m.idleRefreshStarts.get())
    }
}
