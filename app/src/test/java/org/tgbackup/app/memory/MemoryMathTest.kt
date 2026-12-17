package org.tgbackup.app.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemoryMathTest {
    private val gb = 1024L * 1024 * 1024

    @Test
    fun eachStepIsAnsweredOnce() {
        val a = MemoryAlarm(8 * gb)
        assertNull(a.check(gb / 2))
        assertEquals(10, a.check(gb))
        assertNull(a.check(gb))
        assertEquals(50, a.check(5 * gb))
    }

    @Test
    fun copiedCountsOnlyGrowthSinceStart() {
        val c = CopiedCounter()
        assertEquals(0, c.update(mapOf("a" to 1000L)))
        assertEquals(10, c.update(mapOf("a" to 1010L, "b" to 400L)))
        assertEquals(13, c.update(mapOf("a" to 1012L, "b" to 401L)))
    }

    @Test
    fun perMessageNeedsEnoughCopies() {
        assertNull(kbPerMessage(1L shl 20, 999))
        assertEquals(27, kbPerMessage(27L * 1024 * 1000, 1000))
    }

    @Test
    fun onlyBadExitsAreNamed() {
        assertEquals("low-memory", exitReasonName(3))
        assertEquals("native-crash", exitReasonName(5))
        assertNull(exitReasonName(10)) // user requested
    }
}
