package org.tgbackup.app.tg

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RefreshTest {
    private fun usage(created: Long = 0L, work: Long = 0L, handled: Int = 0) =
        AccountUsage(created).also { it.addWork(work); it.addHandled(handled) }

    @Test
    fun periodicDueNeedsBothWorkAndMessages() {
        val now = 100_000_000L
        assertFalse(RefreshPolicy.periodicDue(listOf(usage(work = RefreshPolicy.PERIODIC_WORK_MS, handled = (RefreshPolicy.PERIODIC_HANDLED - 1).toInt())), now, 0L))
        assertFalse(RefreshPolicy.periodicDue(listOf(usage(work = RefreshPolicy.PERIODIC_WORK_MS - 1, handled = (RefreshPolicy.PERIODIC_HANDLED * 5).toInt())), now, 0L))
        assertTrue(RefreshPolicy.periodicDue(listOf(usage(work = RefreshPolicy.PERIODIC_WORK_MS, handled = RefreshPolicy.PERIODIC_HANDLED.toInt())), now, 0L))
    }

    @Test
    fun periodicDueWaitsBackoff() {
        val now = 100_000_000L
        val u = listOf(usage(work = RefreshPolicy.PERIODIC_WORK_MS, handled = RefreshPolicy.PERIODIC_HANDLED.toInt()))
        assertFalse(RefreshPolicy.periodicDue(u, now, now - (RefreshPolicy.PERIODIC_BACKOFF_MS - 1)))
        assertTrue(RefreshPolicy.periodicDue(u, now, now - RefreshPolicy.PERIODIC_BACKOFF_MS))
    }

    @Test
    fun notFreshAfterTenMinutes() {
        assertFalse(RefreshPolicy.notFresh(usage(created = 0L), 599_999L))
        assertTrue(RefreshPolicy.notFresh(usage(created = 0L), 600_000L))
    }

    @Test
    fun freshAccountIsNotRefreshed() {
        assertFalse(RefreshPolicy.wantsAfterStop(usage(work = RefreshPolicy.AFTER_STOP_WORK_MS * 10), RefreshPolicy.MIN_AGE_MS - 1))
    }

    @Test
    fun enoughWorkIsEnough() {
        assertTrue(RefreshPolicy.wantsAfterStop(usage(work = RefreshPolicy.AFTER_STOP_WORK_MS), 700_000L))
    }

    @Test
    fun enoughMessagesAreEnough() {
        assertTrue(RefreshPolicy.wantsAfterStop(usage(handled = RefreshPolicy.AFTER_STOP_HANDLED.toInt()), 700_000L))
    }

    @Test
    fun littleActivityIsNotEnough() {
        assertFalse(RefreshPolicy.wantsAfterStop(usage(work = RefreshPolicy.AFTER_STOP_WORK_MS - 1, handled = (RefreshPolicy.AFTER_STOP_HANDLED - 1).toInt()), 700_000L))
    }

    @Test
    fun concurrentRequestsForOneKeyRunOnce() {
        val gate = RefreshGate<String>()
        val first = gate.begin("a")
        assertNotNull(first)
        assertTrue(gate.inProgress("a"))
        assertNull(gate.begin("a"))
        gate.finish("a", RefreshResult.Done)
        assertEquals(RefreshResult.Done, runBlocking { first.await() })
        assertFalse(gate.inProgress("a"))
        assertNotNull(gate.begin("a"))
    }

    @Test
    fun stuckKeyIsNeverRetried() {
        val gate = RefreshGate<String>()
        gate.begin("a")
        gate.finish("a", RefreshResult.Stuck)
        assertNull(gate.begin("a"))
        assertTrue(gate.isStuck("a"))
    }

    @Test
    fun awaitIdleWaitsForOpenRefresh() = runBlocking {
        val gate = RefreshGate<String>()
        gate.begin("a")
        val waiter = async { gate.awaitIdle(listOf("a", "b")) }
        delay(100)
        assertFalse(waiter.isCompleted)
        gate.finish("a", RefreshResult.Done)
        withTimeout(1000) { waiter.await() }
    }

    @Test
    fun awaitIdleReturnsAtOnceWhenNothingOpen() = runBlocking {
        val gate = RefreshGate<String>()
        withTimeout(100) { gate.awaitIdle(listOf("x")) }
    }
}
