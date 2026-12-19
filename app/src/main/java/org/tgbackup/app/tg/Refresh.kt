package org.tgbackup.app.tg

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/** When a stopped account's TDLib instance is worth restarting: enough age and enough accumulated activity. */
object RefreshPolicy {
    const val AFTER_STOP_WORK_MS = 3_600_000L
    const val AFTER_STOP_HANDLED = 2_000L
    const val MIN_AGE_MS = 600_000L
    const val PERIODIC_WORK_MS = 43_200_000L
    const val PERIODIC_HANDLED = 1_000L
    const val PERIODIC_BACKOFF_MS = 1_800_000L
    const val CAUGHT_UP_HANDLED = 5_000L

    fun wantsAfterStop(u: AccountUsage, now: Long): Boolean =
        now - u.createdAt >= MIN_AGE_MS && (u.workMs >= AFTER_STOP_WORK_MS || u.handled >= AFTER_STOP_HANDLED)
}

/** True when some account did [RefreshPolicy.PERIODIC_WORK_MS] of work and handled enough, and the last attempt is old enough. */
fun RefreshPolicy.periodicDue(usages: List<AccountUsage>, now: Long, lastAttemptAt: Long): Boolean =
    (lastAttemptAt == 0L || now - lastAttemptAt >= PERIODIC_BACKOFF_MS) &&
        usages.any { it.workMs >= PERIODIC_WORK_MS && it.handled >= PERIODIC_HANDLED }

/** True when a caught-up job's account handled [RefreshPolicy.CAUGHT_UP_HANDLED] messages, and the last attempt is old enough. */
fun RefreshPolicy.caughtUpDue(usages: List<AccountUsage>, now: Long, lastAttemptAt: Long): Boolean =
    (lastAttemptAt == 0L || now - lastAttemptAt >= PERIODIC_BACKOFF_MS) &&
        usages.any { it.handled >= CAUGHT_UP_HANDLED }

fun RefreshPolicy.notFresh(u: AccountUsage, now: Long): Boolean = now - u.createdAt >= MIN_AGE_MS

enum class RefreshResult { Done, Skipped, Stuck, Failed }

/** Merges concurrent refresh requests per key; a key that ended Stuck is never refreshed again. */
class RefreshGate<K : Any> {
    private val open = ConcurrentHashMap<K, CompletableDeferred<RefreshResult>>()
    private val stuck: MutableSet<K> = ConcurrentHashMap.newKeySet()

    fun begin(key: K): CompletableDeferred<RefreshResult>? = synchronized(this) {
        if (key in stuck || open.containsKey(key)) return null
        CompletableDeferred<RefreshResult>().also { open[key] = it }
    }

    fun finish(key: K, result: RefreshResult) {
        val d = synchronized(this) {
            if (result == RefreshResult.Stuck) stuck.add(key)
            open.remove(key)
        }
        d?.complete(result)
    }

    suspend fun awaitIdle(keys: Collection<K>) {
        for (k in keys) open[k]?.await()
    }

    fun isStuck(key: K): Boolean = key in stuck

    fun inProgress(key: K): Boolean = open.containsKey(key)
}
