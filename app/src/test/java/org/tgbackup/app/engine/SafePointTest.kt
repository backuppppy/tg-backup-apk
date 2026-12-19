package org.tgbackup.app.engine

import org.tgbackup.app.data.JobMode
import org.tgbackup.app.data.Progress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun fastKeepsAnOpenWaveWithOneSenderLeft() {
        val open = Progress(lastId = 100, waveStart = 101, waveEnd = 300, workerLast = mapOf(0 to 150L, 1 to 250L), waveChunk = 100)
        val closed = Progress(lastId = 300)
        // One sender left mid-wave (a stuck account taken out): the wave is finished in fast mode, never ordered from lastId.
        assertTrue(useFast(JobMode.FAST, 1, open))
        // One sender and no open wave: ordered as before.
        assertFalse(useFast(JobMode.FAST, 1, closed))
        assertTrue(useFast(JobMode.FAST, 2, closed))
        // An ordered job never goes fast.
        assertFalse(useFast(JobMode.ORDERED, 1, open))
        assertFalse(useFast(JobMode.ORDERED, 3, closed))
    }
}
