package org.tgbackup.app.ui

import org.tgbackup.app.tg.AccountCache
import org.tgbackup.app.tg.CacheCleanAccount
import org.tgbackup.app.tg.CacheCleanState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CacheScreenTest {
    @Test
    fun sizesReadAsAndroidShowsThem() {
        // Android's 7.12GB is the 6.6GB this screen showed when 1GB was 1024MB.
        assertEquals("7.12GB", sizeText(7_120_000_000))
        assertEquals("1.5GB", sizeText(1_500_000_000))
        assertEquals("2GB", sizeText(2_000_000_000))
        assertEquals("320MB", sizeText(320_400_000))
        assertEquals("13KB", sizeText(12_300))
        assertEquals("0MB", sizeText(0))
        assertEquals("0MB", sizeText(-5))
    }

    @Test
    fun theFieldReadsAndroidMbOrGbIntoTheEngineMb() {
        assertEquals(954L, limitMbOf("1", gb = true)) // 1,000,000,000 bytes
        assertEquals(1431L, limitMbOf("1.5", gb = true))
        assertEquals(1431L, limitMbOf("1,5", gb = true))
        assertEquals(488L, limitMbOf("512", gb = false))
        assertNull(limitMbOf("", gb = false))
        assertNull(limitMbOf("-2", gb = true))
        assertNull(limitMbOf("abc", gb = true))
    }

    @Test
    fun aSavedLimitOpensInAndroidUnits() {
        assertEquals("1.07" to true, limitFieldOf(1024))
        assertEquals("1" to true, limitFieldOf(954))
        assertEquals("268" to false, limitFieldOf(256))
        // What is typed comes back as typed.
        assertEquals("2.5" to true, limitFieldOf(limitMbOf("2.5", gb = true)!!))
    }

    @Test
    fun eachAccountShowsWhatItTakesAgainstTheLimit() {
        assertEquals(
            "A — 310MB מתוך 1.07GB (מדיה 10MB · מסד הודעות 300MB)",
            accountLine(AccountCache("a", "A", false, 10_000_000, 300_000_000, 0), 1024),
        )
        assertEquals(
            "B — 1.8GB מתוך 1.07GB ⚠️ מעל המגבלה (מדיה 100MB · מסד הודעות 1.5GB · גיבוי איפוס 200MB)",
            accountLine(AccountCache("b", "B", false, 100_000_000, 1_500_000_000, 200_000_000), 1024),
        )
    }

    @Test
    fun aCleanLineShowsWhatAnAccountFreedOrThatItWasLeft() {
        assertEquals("שני — נמחקו 20MB", cleanAccountLine(CacheCleanAccount("שני", 20_000_000)))
        assertEquals("שני — לא נוקה (לא מחובר, באמצע רענון או שגיאה)", cleanAccountLine(CacheCleanAccount("שני", 0, skipped = true)))
    }

    @Test
    fun theCleanReadsAsItGoesAndAtTheEnd() {
        assertEquals("", cleanText(CacheCleanState()))
        assertEquals("אין מה למחוק — אין קבצי מדיה באף חשבון", cleanText(CacheCleanState(finishedAt = 5)))
        assertEquals(
            "מנקה את שני (3/19) — נמחקו עד עכשיו 300MB (40 קבצים)",
            cleanText(CacheCleanState(running = true, done = 2, total = 19, current = "שני", files = 40, freedBytes = 300_000_000)),
        )
        assertEquals(
            "הניקוי הסתיים — נמחקו 1.5GB (50 קבצים) מ-1 חשבונות",
            cleanText(
                CacheCleanState(
                    done = 2, total = 2, files = 50, freedBytes = 1_500_000_000, finishedAt = 9,
                    accounts = listOf(CacheCleanAccount("a", 1_500_000_000), CacheCleanAccount("b", 0, skipped = true)),
                ),
            ),
        )
    }
}
