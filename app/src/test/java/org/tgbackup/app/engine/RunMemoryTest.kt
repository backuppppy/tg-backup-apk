package org.tgbackup.app.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RunMemoryTest {
    private var t = 1_000_000L
    private val memory = RunMemory { t }

    @Test
    fun sameLimiterForSameAccountAndLimit() {
        assertSame(memory.limiter("a", 25), memory.limiter("a", 25))
        assertNotSame(memory.limiter("a", 25), memory.limiter("a", 30))
        assertNotSame(memory.limiter("a", 25), memory.limiter("b", 25))
    }

    @Test
    fun rotationStateFollowsAccountIdNotIndex() {
        val r1 = SenderRotation(2) { t }
        r1.busy(1, t + 10_000)
        memory.saveRotation(r1, listOf("a", "b"))
        val r2 = SenderRotation(2) { t }
        memory.loadRotation(r2, listOf("b", "a"))
        assertTrue(r2.stateOf(0).first >= t + 10_000)
        assertTrue(r2.isHot(0))
        assertEquals(0L, r2.stateOf(1).first)
        assertEquals(0L, r2.stateOf(1).second)
    }

    @Test
    fun pastValuesAreNotCarried() {
        val r1 = SenderRotation(1) { t }
        r1.busy(0, t + 10_000)
        memory.saveRotation(r1, listOf("a"))
        // Long after the FloodWait and the hot window that followed it.
        t += 10_000_000
        val r2 = SenderRotation(1) { t }
        memory.loadRotation(r2, listOf("a"))
        assertEquals(0L to 0L, r2.stateOf(0))
    }

    @Test
    fun hotOnlyIsCarriedAfterTheWaitEnded() {
        val r1 = SenderRotation(1) { t }
        r1.busy(0, t + 10_000)
        memory.saveRotation(r1, listOf("a"))
        t += 20_000
        val r2 = SenderRotation(1) { t }
        memory.loadRotation(r2, listOf("a"))
        assertEquals(0L, r2.stateOf(0).first)
        assertTrue(r2.isHot(0))
    }

    @Test
    fun anIdleRotationDoesNotEraseSavedState() {
        // Ordered mode saves its turns, then the run saves the fast mode's rotation, untouched in that run.
        val ordered = SenderRotation(2) { t }
        ordered.busy(0, t + 10_000)
        memory.saveRotation(ordered, listOf("a", "b"))
        memory.saveRotation(SenderRotation(2) { t }, listOf("a", "b"))
        val next = SenderRotation(2) { t }
        memory.loadRotation(next, listOf("a", "b"))
        assertTrue(next.stateOf(0).first >= t + 10_000)
    }

    @Test
    fun theLastSafePointIsKeptWithItsBlocker() {
        assertEquals(0L, memory.safePointAt)
        memory.noteSafePoint("A: 1 שליחות פתוחות")
        assertEquals(1_000_000L, memory.safePointAt)
        assertEquals("A: 1 שליחות פתוחות", memory.safePointBlock)
        t = 2_000_000L
        memory.noteSafePoint(null)
        assertEquals(2_000_000L, memory.safePointAt)
        assertEquals(null, memory.safePointBlock)
    }
}
