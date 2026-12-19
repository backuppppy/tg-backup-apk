package org.tgbackup.app.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SafePointTest {
    @Test
    fun exitsOnlyWhenWantedQuietAndIdle() {
        for (wanted in listOf(false, true)) {
            for (quiet in listOf(false, true)) {
                for (idle in listOf(false, true)) {
                    assertEquals(
                        wanted && quiet && idle,
                        exitForRefresh(wanted, quiet, idle),
                        "wanted=$wanted quiet=$quiet idle=$idle",
                    )
                }
            }
        }
    }

    @Test
    fun notSafeWhileAnAccountIsBusy() {
        assertFalse(exitForRefresh(wanted = true, allQuiet = false, cleanupIdle = true))
    }
}
