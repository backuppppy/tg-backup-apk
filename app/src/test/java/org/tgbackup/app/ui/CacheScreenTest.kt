package org.tgbackup.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CacheScreenTest {
    @Test
    fun theFieldReadsMbOrGb() {
        assertEquals(512L, limitMbOf("512", gb = false))
        assertEquals(1536L, limitMbOf("1.5", gb = true))
        assertEquals(1536L, limitMbOf("1,5", gb = true))
        assertNull(limitMbOf("", gb = false))
        assertNull(limitMbOf("-2", gb = true))
        assertNull(limitMbOf("abc", gb = true))
    }

    @Test
    fun theSummaryMultipliesByAccounts() {
        assertEquals("1.0GB × 19 חשבונות = עד 19.0GB בסך הכול", cacheSummary(1024, 19))
        assertEquals("", cacheSummary(null, 19))
    }
}
