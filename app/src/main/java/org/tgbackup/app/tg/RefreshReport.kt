package org.tgbackup.app.tg

import io.sentry.Sentry
import io.sentry.SentryLevel

/**
 * What one account refresh did, gathered while it runs and sent to Sentry at its end. Holds only the internal
 * account id: never a phone, a bot token or a user name.
 */
class RefreshFacts(val accountId: String, val isBot: Boolean, val startedAt: Long = System.currentTimeMillis()) {
    /** "true", "false" or "rolled_back". */
    @Volatile var dbReset: String = "false"

    /** The db-reset event to send ("ok", "rolled_back", "skipped_rename_failed"), or null when no reset was tried. */
    @Volatile var resetEvent: String? = null
    @Volatile var workHours: String = ""
    @Volatile var handled: Long = 0
    @Volatile var memoryBefore: String = ""
    @Volatile var memoryAfterOpen: String = ""
    @Volatile var dbSizeMbBefore: Long? = null
    @Volatile var optimizeDeletedFiles: Int? = null
    @Volatile var optimizeDeletedMb: Long? = null
}

/** One Sentry event per account refresh (Skipped is not sent), and one per db reset. Never throws. */
object RefreshReport {
    fun fields(
        result: RefreshResult,
        reason: String,
        facts: RefreshFacts,
        now: Long = System.currentTimeMillis(),
    ): Pair<Map<String, String>, Map<String, String>> {
        val tags = linkedMapOf(
            "refresh_reason" to reason,
            "refresh_result" to result.name,
            "db_reset" to facts.dbReset,
            "account_kind" to if (facts.isBot) "bot" else "user",
        )
        val extras = linkedMapOf(
            "account_id" to facts.accountId,
            "duration_s" to ((now - facts.startedAt).coerceAtLeast(0) / 1000).toString(),
            "work_hours" to facts.workHours,
            "handled" to facts.handled.toString(),
            "memory_before" to facts.memoryBefore,
            "memory_after_open" to facts.memoryAfterOpen,
            "db_size_mb_before" to (facts.dbSizeMbBefore?.toString() ?: "-"),
            "optimize_deleted_files" to (facts.optimizeDeletedFiles?.toString() ?: "-"),
            "optimize_deleted_mb" to (facts.optimizeDeletedMb?.toString() ?: "-"),
        )
        return tags to extras
    }

    /** Sends "tdlib-refresh: <result>"; returns false (nothing sent) for [RefreshResult.Skipped]. */
    fun send(result: RefreshResult, reason: String, facts: RefreshFacts, now: Long = System.currentTimeMillis()): Boolean {
        if (result == RefreshResult.Skipped) return false
        val level = if (result == RefreshResult.Done) SentryLevel.INFO else SentryLevel.WARNING
        capture("tdlib-refresh: ${result.name}", level, fields(result, reason, facts, now))
        return true
    }

    /** Sends "tdlib-db-reset: <outcome>" (ok, rolled_back, skipped_rename_failed). */
    fun sendDbReset(outcome: String, facts: RefreshFacts) {
        val level = if (outcome == "ok") SentryLevel.INFO else SentryLevel.WARNING
        capture(
            "tdlib-db-reset: $outcome",
            level,
            mapOf("db_reset" to outcome, "account_kind" to if (facts.isBot) "bot" else "user") to
                mapOf("account_id" to facts.accountId, "db_size_mb_before" to (facts.dbSizeMbBefore?.toString() ?: "-")),
        )
    }

    private fun capture(text: String, level: SentryLevel, f: Pair<Map<String, String>, Map<String, String>>) {
        runCatching {
            Sentry.captureMessage(text, level) { s ->
                // Breadcrumbs may hold log lines with names or chats (Android adds them by itself): never sent here.
                s.clearBreadcrumbs()
                f.first.forEach { (k, v) -> s.setTag(k, v) }
                f.second.forEach { (k, v) -> s.setExtra(k, v) }
            }
        }
    }
}
