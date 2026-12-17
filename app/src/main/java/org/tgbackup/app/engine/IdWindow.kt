package org.tgbackup.app.engine

/**
 * The next server ids to read: after [after], at most [max] of them, never past [latest] (the source's newest).
 * Empty when caught up. Jobs read messages by these ids (getMessages), not by browsing history: one request per window.
 */
fun idWindow(after: Long, latest: Long, max: Int): LongRange =
    if (after >= latest) LongRange.EMPTY else (after + 1)..minOf(after + max, latest)

/** TDLib message ids of server ids (TDLib keeps the server id in the high bits). */
fun tdlibIds(serverIds: LongRange): LongArray = LongArray((serverIds.last - serverIds.first + 1).toInt().coerceAtLeast(0)) {
    (serverIds.first + it) shl 20
}

/**
 * Whether a TDLib message id is a server message's (its low 20 bits are 0). A message still being sent, a scheduled one
 * or a local one has other bits set, and its "server id" is not a real message number.
 */
fun isServerMessageId(tdlibId: Long): Boolean = (tdlibId and 0xFFFFF) == 0L

/** Fast mode's slice per account in a wave: the per-minute limit (1..100); 0 (no limit) gives 25. */
fun sliceSize(limit: Int): Int = if (limit <= 0) DEFAULT_SLICE else limit.coerceAtMost(MAX_SLICE)

/** The slice size a saved wave was opened with; 0 = a wave saved before the size was stored, which used 25. */
fun waveSliceSize(waveChunk: Int): Int = if (waveChunk > 0) waveChunk else DEFAULT_SLICE

const val DEFAULT_SLICE = 25
const val MAX_SLICE = 100

/** The most messages one account sends in a row in ordered mode (Job.messagesPerTurn). */
const val MAX_MESSAGES_PER_TURN = 10

/** What [scanForward] found. [NoneUpTo] = no message up to and including `latest`. */
sealed interface ScanResult {
    data class Found(val id: Long) : ScanResult
    data object NoneUpTo : ScanResult
    data object Failed : ScanResult
}

/**
 * The next id after [after] in one history answer [ids]: [ScanResult.Found] for the smallest above [after] when it is
 * at most [latest], [ScanResult.NoneUpTo] when that smallest is past [latest], and null when no id is above [after]
 * (TDLib may answer with only older messages first: ask again, never read it as the end of the source).
 */
internal fun pickNextAfter(after: Long, latest: Long, ids: List<Long>): ScanResult? {
    val next = ids.filter { it > after }.minOrNull() ?: return null
    return if (next <= latest) ScanResult.Found(next) else ScanResult.NoneUpTo
}

/**
 * Where the position goes after an id window that ended at [windowEnd] held no message: to [margin] ids before the next
 * existing message ([next] found past the window; never back below the window's end), to [margin] ids before [latest]
 * when nothing exists up to it, else (a failed search) to the window's end as before. A failure never jumps.
 *
 * [margin]: a regular account finds the next message in one history page, and that page has been seen to leave out
 * ids just below the one it returns (758275 came back while 758273-4 existed). Landing [margin] ids early makes the
 * next window read those ids by number, so an id the history left out is still read. A bot's search reads every id by
 * number, so its margin is 0.
 */
internal fun afterEmptyWindow(windowEnd: Long, latest: Long, next: ScanResult, margin: Int = 0): Long = when (next) {
    is ScanResult.Found -> if (next.id > windowEnd) maxOf(windowEnd, next.id - 1 - margin) else windowEnd
    // The newest message may sit just past what the history page showed: land [margin] early here too (future change 29).
    ScanResult.NoneUpTo -> maxOf(windowEnd, latest - margin)
    ScanResult.Failed -> windowEnd
}

/**
 * The smallest existing id after [after], never reading past [latest]. Reads adjacent windows (no holes) of
 * [firstWidth], doubling up to [maxWidth]. [read] returns the ids that exist in a range, or null on failure.
 * [onWindowEmpty] hears the end of every window read in full and found empty: no message exists up to it, so a caller
 * may save it as its position (a search cut short later keeps what it passed).
 */
suspend fun scanForward(
    after: Long,
    latest: Long,
    read: suspend (LongRange) -> List<Long>?,
    firstWidth: Int = 100,
    maxWidth: Int = 1000,
    onWindowEmpty: suspend (readUpTo: Long) -> Unit = {},
): ScanResult {
    var start = after + 1
    var width = firstWidth.toLong()
    while (start <= latest) {
        val end = minOf(start + width - 1, latest)
        val found = read(start..end) ?: return ScanResult.Failed
        found.filter { it > after }.minOrNull()?.let { return ScanResult.Found(it) }
        onWindowEmpty(end)
        start = end + 1
        width = minOf(width * 2, maxWidth.toLong())
    }
    return ScanResult.NoneUpTo
}

/**
 * The newest existing id above [floor]: windows of [step] ending at floor + step*2^k while they are non-empty (or while
 * nothing was seen yet), then a binary search between the last non-empty point and the first empty one. A channel may
 * have holes wider than [step] in the middle, so after the search converges on T, windows ending at T + step*2^j
 * (j = 1..[GAP_CHECKS], never past [maxId]) are read; a non-empty one restarts the doubling and the search from the
 * highest id it held. Ends: every round raises the highest id seen, and [maxId] caps it.
 * Limit: a narrow island of ids far from these check points is not sure to be found; live updates and the check
 * every 10 minutes cover new messages.
 * Returns the highest id seen, else [floor] (null when 0). A failed [read] ends the search with what was seen, and so
 * does running out of [maxReads] reads in all (the checks past T included): a sparse channel keeps crossing "holes".
 */
suspend fun probeLatest(
    floor: Long,
    read: suspend (LongRange) -> List<Long>?,
    step: Int = 100,
    maxId: Long = Int.MAX_VALUE.toLong(),
    maxReads: Int = 200,
): Long? = probeLatestOutcome(floor, read, step, maxId, maxReads).latest

/**
 * What [probeLatestOutcome] found: [latest] as [probeLatest] returns it, and [readFailed] = a read failed on the way (a
 * 429, a timeout, an error). With nothing seen, [readFailed] tells "could not read" from "read and saw nothing".
 * Running out of reads is not a failure: every read it made was answered.
 */
data class Probe(val latest: Long?, val readFailed: Boolean)

/** [probeLatest], also telling whether a read failed (see [Probe]). */
suspend fun probeLatestOutcome(
    floor: Long,
    read: suspend (LongRange) -> List<Long>?,
    step: Int = 100,
    maxId: Long = Int.MAX_VALUE.toLong(),
    maxReads: Int = 200,
): Probe {
    val fallback = if (floor > 0) floor else null
    if (floor >= maxId) return Probe(fallback, false)
    var seen: Long? = null
    var failed = false
    var readFailed = false
    var reads = 0
    suspend fun nonEmptyAt(x: Long): Boolean {
        // Out of reads ends the search like a failed read: with what was seen.
        if (reads >= maxReads) { failed = true; return false }
        reads++
        val ids = read((x - step + 1)..x)
        if (ids == null) { failed = true; readFailed = true; return false }
        val top = ids.filter { it > floor }.maxOrNull() ?: return false
        if (seen == null || top > seen!!) seen = top
        return true
    }
    // The first round starts from [floor] with nothing known; later rounds start from an id known to exist.
    var base = floor
    var lastFull = -1L
    while (true) {
        var empty = -1L
        var mult = step.toLong()
        while (true) {
            val x = minOf(base + mult, maxId)
            if (nonEmptyAt(x)) lastFull = x
            else if (failed) return Probe(seen ?: fallback, readFailed)
            else if (lastFull >= 0) { empty = x; break }
            if (x >= maxId) return Probe(seen ?: fallback, readFailed)
            mult *= 2
        }
        var lo = lastFull
        var hi = empty
        while (hi - lo > step) {
            val mid = (lo + hi) / 2
            if (nonEmptyAt(mid)) lo = mid
            else if (failed) return Probe(seen ?: fallback, readFailed)
            else hi = mid
        }
        // Look past the converged top for holes wider than one window.
        val top = seen ?: return Probe(fallback, readFailed)
        var crossed = false
        for (j in 1..GAP_CHECKS) {
            val x = minOf(top + (step.toLong() shl j), maxId)
            if (x <= top) break
            if (nonEmptyAt(x)) { crossed = true; break }
            if (failed) return Probe(seen ?: fallback, readFailed)
            if (x >= maxId) break
        }
        if (!crossed) return Probe(seen ?: fallback, readFailed)
        base = seen!!
        lastFull = base
    }
}

/** How many doubling windows [probeLatest] reads past a converged top before it trusts it (step*2^12 ids). */
const val GAP_CHECKS = 12
