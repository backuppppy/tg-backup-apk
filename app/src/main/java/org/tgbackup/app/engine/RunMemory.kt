package org.tgbackup.app.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * What one job's run knows of its accounts and keeps when [JobManager] builds a new runner (a restart after an error,
 * a refresh): the per-minute limiters, the FloodWaits and the hot windows after them, the fast mode's stuck accounts,
 * and a caught-up bot's last full probe. Kept by account id: a runner's account list (and so its indices) may change
 * between runners. Only values still in the future are kept and put back.
 */
class RunMemory(private val now: () -> Long = System::currentTimeMillis) {
    private val limiters = ConcurrentHashMap<String, RateLimiter>()

    /** FloodWait end and hot window end, by account id. */
    private val rotation = HashMap<String, Pair<Long, Long>>()

    /** Fast mode: until when an account is stuck (a long FloodWait), by account id. */
    val stuckUntil = ConcurrentHashMap<String, Long>()

    /** When a runner last reached a safe point while a refresh was wanted (0 = not in this run), and what blocked it. */
    @Volatile var safePointAt: Long = 0
        private set
    @Volatile var safePointBlock: String? = null
        private set

    /** Notes a safe point reached while a refresh was wanted: [block] is what kept it from leaving, null when nothing. */
    fun noteSafePoint(block: String?) {
        safePointBlock = block
        safePointAt = now()
    }

    /** When a caught-up bot last probed for the newest id in full; 0 = not yet in this job's run. */
    @Volatile var lastBotProbeAt: Long = 0

    /** The same limiter for the same account and limit, across runners (a changed limit gets a new one). */
    fun limiter(accountId: String, perMinute: Int): RateLimiter =
        limiters.getOrPut("$accountId|$perMinute") { RateLimiter(perMinute) }

    /** Keeps the future FloodWaits and hot windows of [r], whose index i is the account [ids]`[i]`. */
    @Synchronized
    fun saveRotation(r: SenderRotation, ids: List<String>) {
        val t = now()
        // Saved ones that ended are dropped; a rotation that knows less (an idle one) never erases what is kept.
        rotation.entries.removeAll { (_, v) -> v.first <= t && v.second <= t }
        ids.forEachIndexed { i, id ->
            val (busy, hot) = r.stateOf(i)
            val old = rotation[id] ?: (0L to 0L)
            val b = maxOf(old.first, busy.takeIf { it > t } ?: 0L)
            val h = maxOf(old.second, hot.takeIf { it > t } ?: 0L)
            if (b > 0 || h > 0) rotation[id] = b to h
        }
    }

    /** Puts the kept future FloodWaits and hot windows back into [r], whose index i is the account [ids]`[i]`. */
    @Synchronized
    fun loadRotation(r: SenderRotation, ids: List<String>) {
        val t = now()
        ids.forEachIndexed { i, id ->
            val (busy, hot) = rotation[id] ?: return@forEachIndexed
            val b = busy.takeIf { it > t } ?: 0L
            val h = hot.takeIf { it > t } ?: 0L
            if (b > 0 || h > 0) r.restore(i, b, h)
        }
    }
}
