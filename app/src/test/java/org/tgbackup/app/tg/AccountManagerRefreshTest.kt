package org.tgbackup.app.tg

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
}
