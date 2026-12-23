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

    @Test
    fun aSafePointBlockNamesEachBlocker() {
        assertEquals(null, safePointBlock(false, emptyList(), 0))
        assertEquals("המשימה מושהית", safePointBlock(true, emptyList(), 0))
        assertEquals(
            "A: 1 שליחות פתוחות; B: 2 שליחות שפג זמנן (3 שעות) בלי תשובה מטלגרם; 3 הורדות מוקדמות שלא יישלחו עדיין רצות",
            safePointBlock(
                false,
                listOfNotNull(org.tgbackup.app.tg.notQuietText("A", 1, 0), org.tgbackup.app.tg.notQuietText("B", 0, 2)),
                3,
            ),
        )
    }

    @Test
    fun aQuietAccountHasNoReason() {
        assertEquals(null, org.tgbackup.app.tg.notQuietText("A", 0, 0))
        assertEquals("A: 1 שליחות פתוחות, 1 שליחות שפג זמנן (3 שעות) בלי תשובה מטלגרם", org.tgbackup.app.tg.notQuietText("A", 1, 1))
    }

    @Test
    fun theGiveUpDetailSaysWhetherASafePointCameAndWhatBlockedIt() {
        val since = 1_000_000L
        assertEquals("never-reached", noSafePointDetail(since, 0, null, since + 7_200_000).first)
        assertEquals("never-reached", noSafePointDetail(since, since - 1, "המשימה מושהית", since + 7_200_000).first)
        assertEquals("not-blocked", noSafePointDetail(since, since, null, since + 7_200_000).first)
        assertEquals("paused", noSafePointDetail(since, since, "המשימה מושהית", since + 1).first)
        val sends = org.tgbackup.app.tg.notQuietText("A", 1, 0)!!
        assertEquals("open-send", noSafePointDetail(since, since, sends, since + 1).first)
        val abandoned = org.tgbackup.app.tg.notQuietText("A", 0, 1)!!
        assertEquals("abandoned-send", noSafePointDetail(since, since, abandoned, since + 1).first)
        val cleanup = safePointBlock(false, emptyList(), 2)!!
        val (kind, text) = noSafePointDetail(since, since + 60_000, cleanup, since + 60_000 + 5 * 60_000)
        assertEquals("prefetch-cleanup", kind)
        assertEquals("בנקודה הבטוחה האחרונה (לפני 5 דק'): 2 הורדות מוקדמות שלא יישלחו עדיין רצות", text)
    }
}
