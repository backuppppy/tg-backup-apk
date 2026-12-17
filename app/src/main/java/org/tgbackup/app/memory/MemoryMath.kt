package org.tgbackup.app.memory

/**
 * The step of memory use the app reached: [check] answers each step of [steps] (percent of the phone's RAM) once, the
 * first time it is passed, and the highest one when several are passed at once. (Same as the desktop's MemoryAlarm.)
 */
class MemoryAlarm(private val totalRam: Long, private val steps: List<Int> = listOf(10, 25, 50, 75)) {
    private var reached = 0

    @Synchronized
    fun check(bytes: Long): Int? {
        if (totalRam <= 0) return null
        val pct = bytes * 100 / totalRam
        val top = steps.filter { it > reached && pct >= it }.maxOrNull() ?: return null
        reached = top
        return top
    }
}

/**
 * Counts the messages copied since the app started, from the jobs' cumulative totals: a job's growth is added, a total
 * that went down (a reset job) or a new job starts from its current number.
 */
class CopiedCounter {
    private val seen = HashMap<String, Long>()
    var sinceStart = 0L
        private set

    @Synchronized
    fun update(totals: Map<String, Long>): Long {
        for ((id, total) in totals) {
            val prev = seen[id]
            if (prev != null && total > prev) sinceStart += total - prev
            seen[id] = total
        }
        return sinceStart
    }
}

/** Kilobytes the memory grew per message copied, or null before [minCopies] (too few to tell). */
fun kbPerMessage(growthBytes: Long, copied: Long, minCopies: Long = 1_000): Long? =
    if (copied < minCopies) null else growthBytes / copied / 1024

/** Android's exit reasons worth a report (ApplicationExitInfo.REASON_*), by number: a name, or null to skip. */
fun exitReasonName(reason: Int): String? = when (reason) {
    3 -> "low-memory" // REASON_LOW_MEMORY
    4 -> "crash" // REASON_CRASH
    5 -> "native-crash" // REASON_CRASH_NATIVE
    6 -> "anr" // REASON_ANR
    9 -> "excessive-resource" // REASON_EXCESSIVE_RESOURCE_USAGE
    else -> null
}
