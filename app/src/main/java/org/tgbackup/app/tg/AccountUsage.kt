package org.tgbackup.app.tg

import java.util.concurrent.atomic.AtomicLong

/** Activity counters of one TDLib instance of an account: work time and handled messages since it was created. */
class AccountUsage(val createdAt: Long) {
    private val work = AtomicLong()
    private val seen = AtomicLong()

    val workMs: Long get() = work.get()
    val handled: Long get() = seen.get()

    fun addWork(ms: Long) {
        if (ms > 0) work.addAndGet(ms)
    }

    fun addHandled(n: Int) {
        if (n > 0) seen.addAndGet(n.toLong())
    }

    fun describe(now: Long): String =
        "פעיל ${hm(now - createdAt)} שעות, ${hm(workMs)} שעות עבודה, ${"%,d".format(handled)} הודעות"

    private fun hm(ms: Long): String {
        val minutes = ms.coerceAtLeast(0) / 60_000
        return "%d:%02d".format(minutes / 60, minutes % 60)
    }
}

/** An instance is quiet when no send is open and no abandoned (timed-out) send is still unanswered. */
internal fun quiet(pending: Int, abandoned: Int): Boolean = pending == 0 && abandoned == 0

/** [AccountClient.notQuietReason]'s text: null when quiet. */
internal fun notQuietText(tag: String, pending: Int, abandoned: Int): String? {
    if (quiet(pending, abandoned)) return null
    val parts = buildList {
        if (pending > 0) add("$pending שליחות פתוחות")
        if (abandoned > 0) add("$abandoned שליחות שפג זמנן (3 שעות) בלי תשובה מטלגרם")
    }
    return "$tag: ${parts.joinToString(", ")}"
}
