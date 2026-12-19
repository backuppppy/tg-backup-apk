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
    fun freshAccountIsNotRefreshed() {
        assertFalse(RefreshPolicy.wantsAfterStop(usage(work = 36_000_000L), 599_999L))
    }

    @Test
    fun hourOfWorkIsEnough() {
        assertTrue(RefreshPolicy.wantsAfterStop(usage(work = 3_600_000L), 700_000L))
    }

    @Test
    fun twoThousandMessagesAreEnough() {
        assertTrue(RefreshPolicy.wantsAfterStop(usage(handled = 2000), 700_000L))
    }

    @Test
    fun littleActivityIsNotEnough() {
        assertFalse(RefreshPolicy.wantsAfterStop(usage(work = 3_599_999L, handled = 1999), 700_000L))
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
