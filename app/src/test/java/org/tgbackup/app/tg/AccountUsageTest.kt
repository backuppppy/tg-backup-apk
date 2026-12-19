package org.tgbackup.app.tg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountUsageTest {
    @Test
    fun countersStartAtZero() {
        val u = AccountUsage(1000)
        assertEquals(0, u.workMs)
        assertEquals(0, u.handled)
    }

    @Test
    fun addWorkAndHandledAccumulate() {
        val u = AccountUsage(0)
        u.addWork(500); u.addWork(250); u.addHandled(3); u.addHandled(2)
        assertEquals(750, u.workMs)
        assertEquals(5, u.handled)
    }

    @Test
    fun negativeValuesAreIgnored() {
        val u = AccountUsage(0)
        u.addWork(-5); u.addHandled(-1)
        assertEquals(0, u.workMs)
        assertEquals(0, u.handled)
    }

    @Test
    fun describeShowsHoursAndCount() {
        val u = AccountUsage(0)
        u.addWork(5_400_000); u.addHandled(48210)
        val s = u.describe(now = 7_200_000)
        assertTrue("1:30 שעות עבודה" in s, s)
        assertTrue("48,210 הודעות" in s, s)
        assertTrue("פעיל 2:00 שעות" in s, s)
    }

    @Test
    fun isQuietTrueWhenNothingOpen() = assertTrue(quiet(0, 0))

    @Test
    fun isQuietFalseWhilePending() = assertFalse(quiet(1, 0))

    @Test
    fun isQuietFalseWhileAbandonedSendIsUnanswered() = assertFalse(quiet(0, 1))
}
