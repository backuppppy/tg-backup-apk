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
    fun eachAccountShowsWhatItTakesAgainstTheLimit() {
        val mb = org.tgbackup.app.tg.CacheLimit.MB
        assertEquals(
            "A — 310MB מתוך 1.0GB (מדיה 10MB · מסד הודעות 300MB)",
            accountLine(org.tgbackup.app.tg.AccountCache("a", "A", false, 10 * mb, 300 * mb, 0), 1024),
        )
        assertEquals(
            "B — 1.8GB מתוך 1.0GB ⚠️ מעל המגבלה (מדיה 100MB · מסד הודעות 1.5GB · גיבוי איפוס 200MB)",
            accountLine(org.tgbackup.app.tg.AccountCache("b", "B", false, 100 * mb, 1500 * mb, 200 * mb), 1024),
        )
    }

    @Test
    fun aCleanLineShowsWhatAnAccountFreedOrThatItWasLeft() {
        val mb = org.tgbackup.app.tg.CacheLimit.MB
        assertEquals("שני — נמחקו 20MB", cleanAccountLine(org.tgbackup.app.tg.CacheCleanAccount("שני", 20 * mb)))
        assertEquals(
            "שני — לא נוקה (לא מחובר, באמצע רענון או שגיאה)",
            cleanAccountLine(org.tgbackup.app.tg.CacheCleanAccount("שני", 0, skipped = true)),
        )
    }
}
