package org.tgbackup.app.tg

import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tgbackup.app.data.Account
import org.tgbackup.app.engine.LogBus
import org.tgbackup.app.engine.SentryOnce
import java.io.File

/** Keeps exactly one live [AccountClient] per configured account. */
class AccountManager(private val rootDir: File, private val log: LogBus, private val memory: () -> String = { "" }) {

    private val _clients = MutableStateFlow<Map<String, AccountClient>>(emptyMap())
    val clients: StateFlow<Map<String, AccountClient>> = _clients.asStateFlow()
    /** Internal for tests only (a test holds it to stand for another account's refresh). */
    internal val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Open and stuck refreshes per account id (in memory only: a restart forgets a stuck account). */
    val gate = RefreshGate<String>()

    /** Set when the app is closing: a refresh that already closed an instance does not open a new one. */
    @Volatile
    var shuttingDown = false
        private set

    fun beginShutdown() {
        shuttingDown = true
    }

    private fun dirFor(id: String) = File(rootDir, "tdlib/$id")

    operator fun get(id: String): AccountClient? = _clients.value[id]

    /** Creates clients for new accounts, recreates ones whose API credentials changed, drops removed ones. */
    suspend fun sync(accounts: List<Account>) = mutex.withLock {
        val current = _clients.value.toMutableMap()
        val wanted = accounts.filter { it.apiId != 0 && it.apiHash.isNotBlank() }.associateBy { it.id }

        for ((id, client) in current.toMap()) {
            val acc = wanted[id]
            val credentialsChanged = acc != null &&
                (acc.apiId != client.account.apiId || acc.apiHash != client.account.apiHash || acc.phone != client.account.phone ||
                    acc.botToken != client.account.botToken)
            if ((acc == null || credentialsChanged) && gate.isStuck(id)) {
                // Its instance may still be open on the directory: never close it again or open another one there.
                log.warn("[${client.tag}] 🔄 החשבון תקוע ברענון — שינוי ההגדרות יחול אחרי הפעלה מחדש של התוכנה")
            } else if (acc == null || credentialsChanged) {
                client.close()
                current.remove(id)
            } else if (acc != client.account) {
                // Only the display name changed — keep the live session.
                client.account = acc
            }
        }
        for ((id, acc) in wanted) {
            if (id !in current && !gate.isStuck(id)) {
                current[id] = AccountClient(acc, dirFor(id), log).also { it.start() }
            }
        }
        _clients.value = current
    }

    /** Logs the account out, wipes its local TDLib data and starts a fresh client ready for a new login. */
    suspend fun logout(id: String) = mutex.withLock {
        if (leftAloneWhileStuck(id, "התנתקות")) return@withLock
        val client = _clients.value[id] ?: return@withLock
        client.logOutAndClose()
        client.dispose()
        dirFor(id).deleteRecursively()
        val fresh = AccountClient(client.account, dirFor(id), log).also { it.start() }
        _clients.value = _clients.value + (id to fresh)
    }

    /** One line with every account's instance activity; empty when there are no clients. */
    fun usageLine(now: Long = System.currentTimeMillis()): String {
        val all = clients.value.values
        if (all.isEmpty()) return ""
        return "פעילות חשבונות: " + all.joinToString(" | ") { "${it.tag}: ${it.usage.describe(now)}" }
    }

    /** Removes on-disk data for an account that was deleted from the config. */
    suspend fun purge(id: String) = mutex.withLock {
        if (leftAloneWhileStuck(id, "מחיקה")) return@withLock
        _clients.value[id]?.let { it.logOutAndClose(); it.dispose() }
        _clients.value = _clients.value - id
        dirFor(id).deleteRecursively()
    }

    /** True (with a warning) when [id]'s refresh got stuck: its instance may still be open, so it is not touched. */
    private fun leftAloneWhileStuck(id: String, what: String): Boolean {
        if (!gate.isStuck(id)) return false
        log.warn("[${_clients.value[id]?.tag ?: id}] 🔄 החשבון תקוע ברענון — $what תתאפשר אחרי הפעלה מחדש של התוכנה")
        return true
    }

    // ── Refresh (restart an account's TDLib instance on the same directory) ──

    /** Opens a refresh for each id that has none open and is not stuck; returns those ids. Starts nothing. */
    fun beginRefresh(ids: Collection<String>): List<String> = ids.distinct().filter { gate.begin(it) != null }

    /** Returns once no refresh is open for any of [ids]. */
    suspend fun awaitIdle(ids: Collection<String>) = gate.awaitIdle(ids)

    /**
     * Refreshes each of [ids] (already opened by [beginRefresh]) one by one, and always finishes its gate entry,
     * also on an error or a cancellation (an id not reached is finished as [RefreshResult.Skipped]). An id for which
     * [isBusy] is true when its turn comes (a job started using it meanwhile) is skipped, so a user start never waits
     * for the rest of the queue. A caller cancelled while it waits for the mutex returns at once: that id and the
     * rest finish [RefreshResult.Skipped]. [onStep] is called under this manager's mutex: keep it short and non-blocking, and
     * never call back into this [AccountManager] from it. An exception from it is logged and ignored.
     */
    suspend fun runRefresh(
        ids: List<String>,
        reason: String,
        isBusy: (String) -> Boolean = { false },
        wants: (AccountUsage, Long) -> Boolean = RefreshPolicy::wantsAfterStop,
        onStep: (String) -> Unit = {},
    ): Map<String, RefreshResult> {
        val remaining = LinkedHashSet(ids)
        val results = LinkedHashMap<String, RefreshResult>()
        var anyDone = false
        try {
            for (id in ids.distinct()) {
                // A cancelled caller (a stop) ends after the account in hand: the rest finish Skipped below.
                if (!currentCoroutineContext().isActive) break
                val k = ids.indexOf(id) + 1
                // The wait for the mutex (one for all accounts: another job's refresh may hold it for minutes) can be
                // cancelled: a stop never waits for the queue. Only once it is held does the refresh become uncancellable.
                try {
                    mutex.lock()
                } catch (e: CancellationException) {
                    break // this id and the rest are still in [remaining]: finished Skipped below
                }
                val result = try {
                    withContext(NonCancellable) {
                        remaining.remove(id) // from here on [refreshOne] finishes it
                        refreshOne(id, reason, isBusy, wants, onStep, k, ids.size)
                    }
                } finally {
                    mutex.unlock()
                }
                results[id] = result
                if (result == RefreshResult.Done) anyDone = true
            }
        } finally {
            for (id in remaining) {
                gate.finish(id, RefreshResult.Skipped)
                results.putIfAbsent(id, RefreshResult.Skipped)
            }
            if (anyDone) {
                scope.launch {
                    delay(60_000)
                    log.info("🔄 זיכרון אחרי רענון: ${memory()}")
                }
            }
        }
        return results
    }

    /** Runs a reporting callback; a failure in it is logged and never breaks the refresh. */
    internal inline fun safeStep(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("🔄 דיווח שלב נכשל: ${e.message ?: e::class.simpleName}")
        }
    }

    fun memorySample(): String = memory()

    private suspend fun refreshOne(
        id: String, reason: String, isBusy: (String) -> Boolean,
        wants: (AccountUsage, Long) -> Boolean, onStep: (String) -> Unit, k: Int, n: Int,
    ): RefreshResult {
        var result = RefreshResult.Failed
        try {
            // The caller holds [mutex].
            result = if (isBusy(id)) {
                log.info("[${_clients.value[id]?.tag ?: id}] 🔄 דילוג על רענון — משימה התחילה להשתמש בחשבון")
                RefreshResult.Skipped
            } else {
                refreshLocked(id, reason, wants, onStep, k, n)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("[${_clients.value[id]?.tag ?: id}] 🔄 רענון נכשל: ${e.message ?: e::class.simpleName}")
            result = RefreshResult.Failed
        } finally {
            gate.finish(id, result)
        }
        return result
    }

    /**
     * Under [mutex], so no sync/logout/purge can open a second instance on the directory meanwhile. A new instance is
     * opened only after the old one reported a real AuthorizationStateClosed.
     */
    private suspend fun refreshLocked(
        id: String, reason: String, wants: (AccountUsage, Long) -> Boolean, onStep: (String) -> Unit, k: Int, n: Int,
    ): RefreshResult {
        val now = System.currentTimeMillis()
        val old = _clients.value[id]
        if (old == null || !old.isReady) return RefreshResult.Skipped
        if (!old.isQuiet()) {
            log.info("[${old.tag}] 🔄 דילוג על רענון — יש שליחה פתוחה")
            return RefreshResult.Skipped
        }
        if (!wants(old.usage, now)) return RefreshResult.Skipped

        log.info("[${old.tag}] 🔄 רענון — סיבה: $reason | ${old.usage.describe(now)} | זיכרון לפני: ${memory()}")
        old.setRefreshStep("סוגר")
        safeStep { onStep("🔄 רענון: סוגר את ${old.tag} ($k/$n)") }
        if (!old.closeForRefresh(CLOSE_WAIT_MS, onWaiting = { safeStep { onStep("🔄 רענון: ממתין לסגירת ${old.tag}") } })) {
            // Its auth now says it is stuck (and it is never ready again), so the step label is dropped.
            old.setRefreshStep(null)
            reportStuck(old.tag, id)
            return RefreshResult.Stuck
        }
        val closedSec = (System.currentTimeMillis() - now) / 1000

        if (shuttingDown) {
            _clients.value = _clients.value - id
            log.info("[${old.tag}] 🔄 התוכנה נסגרת — לא נפתח מופע חדש")
            return RefreshResult.Skipped
        }

        var created: AccountClient? = null
        val fresh = try {
            AccountClient(old.account, dirFor(id), log, old.chatCacheSnapshot()).also {
                created = it
                it.setRefreshStep("פותח מחדש")
                safeStep { onStep("🔄 רענון: פותח מחדש את ${old.tag}") }
                it.start()
                _clients.value = _clients.value + (id to it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("[${old.tag}] 🔄 פתיחה מחדש נכשלה: ${e.message ?: e::class.simpleName}")
            val half = created
            if (half != null && !half.closeForRefresh(CLOSE_WAIT_MS)) {
                // The new instance may have opened the database and did not close: keep it, so nothing opens another.
                half.setRefreshStep(null)
                _clients.value = _clients.value + (id to half)
                reportStuck(old.tag, id)
                return RefreshResult.Stuck
            }
            // Nothing is open on the directory any more, so dropping the account is safe.
            _clients.value = _clients.value - id
            log.error("[${old.tag}] 🔄 פתיחה מחדש נכשלה — החשבון יחזור אחרי הפעלה מחדש של התוכנה או שינוי בהגדרות החשבון")
            return RefreshResult.Failed
        }
        log.info("[${fresh.tag}] 🔄 נסגר אחרי $closedSec שנ', נפתח מחדש")

        fresh.setRefreshStep("ממתין לחיבור")
        safeStep { onStep("🔄 רענון: ממתין לחיבור ${fresh.tag}") }
        val ready = try {
            withTimeoutOrNull(300_000) { fresh.awaitReady() } != null
        } finally {
            fresh.setRefreshStep(null)
        }
        return if (ready) {
            log.success("[${fresh.tag}] 🔄 רענון הושלם ב-${(System.currentTimeMillis() - now) / 1000} שנ' (Ready)")
            RefreshResult.Done
        } else {
            log.warn("[${fresh.tag}] 🔄 לא חזר ל-Ready תוך 5 דק'")
            RefreshResult.Failed
        }
    }

    private fun reportStuck(tag: String, id: String) {
        log.error("[$tag] 🔄 החשבון לא נסגר תוך 10 דק' — לא נפתח מופע חדש; לא ינסה שוב עד הפעלה מחדש")
        SentryOnce.message("refresh-stuck|$id", "refresh stuck: account did not close", SentryLevel.WARNING)
    }

    private companion object {
        const val CLOSE_WAIT_MS = 600_000L
    }
}
