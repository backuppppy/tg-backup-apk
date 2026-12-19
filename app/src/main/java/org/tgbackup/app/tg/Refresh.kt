package org.tgbackup.app.tg

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/** When a stopped account's TDLib instance is worth restarting: enough age and enough accumulated activity. */
object RefreshPolicy {
    const val AFTER_STOP_WORK_MS = 3_600_000L
    const val AFTER_STOP_HANDLED = 2_000L
    const val MIN_AGE_MS = 600_000L

    fun wantsAfterStop(u: AccountUsage, now: Long): Boolean =
        now - u.createdAt >= MIN_AGE_MS && (u.workMs >= AFTER_STOP_WORK_MS || u.handled >= AFTER_STOP_HANDLED)
}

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
