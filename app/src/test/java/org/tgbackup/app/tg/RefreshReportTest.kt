package org.tgbackup.app.tg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RefreshReportTest {
    private fun facts() = RefreshFacts(accountId = "acc-7", isBot = false, startedAt = 1_000L).apply {
        workHours = "12.50"
        handled = 5_000
        memoryBefore = "heap 1.2 GB"
        memoryAfterOpen = "heap 0.8 GB"
        dbSizeMbBefore = 1_100
        optimizeDeletedFiles = 42
        optimizeDeletedMb = 7
        dbReset = "true"
    }

    @Test
    fun reportFieldsHaveNoPhoneOrToken() {
        val (tags, extras) = RefreshReport.fields(RefreshResult.Done, "חשבון פנוי 24 שעות", facts(), now = 31_000L)
        assertEquals(setOf("refresh_reason", "refresh_result", "db_reset", "account_kind"), tags.keys)
        assertEquals("חשבון פנוי 24 שעות", tags["refresh_reason"])
        assertEquals("Done", tags["refresh_result"])
        assertEquals("true", tags["db_reset"])
        assertEquals("user", tags["account_kind"])
        for (k in listOf(
            "duration_s", "work_hours", "handled", "memory_before", "memory_after_open",
            "db_size_mb_before", "optimize_deleted_files", "optimize_deleted_mb",
        )) assertTrue(k in extras, k)
        assertEquals("30", extras["duration_s"])
        assertEquals("acc-7", extras["account_id"])
        val keys = (tags.keys + extras.keys).joinToString(" ").lowercase()
        for (bad in listOf("phone", "token", "username", "name")) assertFalse(bad in keys, bad)
        val bot = RefreshFacts(accountId = "b", isBot = true, startedAt = 0L)
        assertEquals("bot", RefreshReport.fields(RefreshResult.Stuck, "x", bot, now = 0L).first["account_kind"])
    }

    @Test
    fun skippedIsNotReported() {
        assertFalse(RefreshReport.send(RefreshResult.Skipped, "x", facts()))
        // Sentry is not initialised in tests: sending is a no-op and never throws.
        assertTrue(RefreshReport.send(RefreshResult.Done, "x", facts()))
        assertTrue(RefreshReport.send(RefreshResult.Failed, "x", facts()))
        RefreshReport.sendDbReset("ok", facts())
    }
}
