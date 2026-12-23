package org.tgbackup.app.engine

import org.tgbackup.app.data.JobMode
import org.tgbackup.app.data.Progress

/**
 * Thrown by a runner at a safe point when a refresh of its TDLib instances is wanted: the loop's head, with no async
 * work open and the progress saved. Never caught inside the runners; [JobManager] handles it.
 */
class RefreshPoint : RuntimeException("refresh point")

/** A runner leaves for a refresh only when one is wanted, no account has a send in flight and the cleanups are done. */
internal fun exitForRefresh(wanted: Boolean, allQuiet: Boolean, cleanupIdle: Boolean): Boolean = wanted && allQuiet && cleanupIdle

/**
 * What kept a safe point from leaving for a refresh: a pause, the accounts' open sends ([notQuiet], one text per
 * account) and the discarded prefetches still running ([cleanupBusy]). Null when nothing did.
 */
internal fun safePointBlock(paused: Boolean, notQuiet: List<String>, cleanupBusy: Int): String? {
    val parts = buildList {
        if (paused) add("המשימה מושהית")
        addAll(notQuiet)
        if (cleanupBusy > 0) add("$cleanupBusy הורדות מוקדמות שלא יישלחו עדיין רצות")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
}

/** Why a refresh flagged at [since] found no safe point, by the run's last look at one ([RunMemory.noteSafePoint]). */
internal fun noSafePointDetail(since: Long, lastAt: Long, lastBlock: String?, now: Long): Pair<String, String> = when {
    lastAt < since -> "never-reached" to "הריצה לא הגיעה לנקודה בטוחה מאז הדרישה (נתקעה בקריאה, בשליחה או בהמתנה)"
    lastBlock == null -> "not-blocked" to "בנקודה הבטוחה האחרונה לא נמצא חסם"
    else -> {
        val kind = when {
            "מושהית" in lastBlock -> "paused"
            "פג זמנן" in lastBlock -> "abandoned-send"
            "שליחות פתוחות" in lastBlock -> "open-send"
            else -> "prefetch-cleanup"
        }
        kind to "בנקודה הבטוחה האחרונה (לפני ${(now - lastAt).coerceAtLeast(0) / 60_000} דק'): $lastBlock"
    }
}

/**
 * Whether a run copies in fast mode: a FAST job with more than one sender, or with a saved wave still open (one sender
 * left mid-wave, e.g. after a stuck account was taken out). The ordered loop would start from lastId (the wave's
 * start) and ignore workerLast, so the wave's copied messages would be sent again; one sender finishes all the wave's
 * slices in turn.
 */
internal fun useFast(mode: JobMode, senders: Int, progress: Progress): Boolean =
    mode == JobMode.FAST && (senders > 1 || progress.waveEnd > progress.lastId)
