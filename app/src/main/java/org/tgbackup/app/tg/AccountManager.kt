package org.tgbackup.app.tg

import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
        val facts = RefreshFacts(id, _clients.value[id]?.account?.isBot ?: false)
        try {
            // The caller holds [mutex].
            result = if (isBusy(id)) {
                log.info("[${_clients.value[id]?.tag ?: id}] 🔄 דילוג על רענון — משימה התחילה להשתמש בחשבון")
                RefreshResult.Skipped
            } else {
                refreshLocked(id, reason, wants, onStep, k, n, facts)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("[${_clients.value[id]?.tag ?: id}] 🔄 רענון נכשל: ${e.message ?: e::class.simpleName}")
            result = RefreshResult.Failed
        } finally {
            gate.finish(id, result)
            runCatching { facts.resetEvent?.let { RefreshReport.sendDbReset(it, facts) } }
            runCatching { RefreshReport.send(result, reason, facts) }
        }
        return result
    }

    /**
     * Under [mutex], so no sync/logout/purge can open a second instance on the directory meanwhile. A new instance is
     * opened only after the old one reported a real AuthorizationStateClosed.
     */
    private suspend fun refreshLocked(
        id: String, reason: String, wants: (AccountUsage, Long) -> Boolean, onStep: (String) -> Unit, k: Int, n: Int,
        facts: RefreshFacts,
    ): RefreshResult {
        val now = System.currentTimeMillis()
        val old = _clients.value[id]
        if (old == null || !old.isReady) return RefreshResult.Skipped
        if (!old.isQuiet()) {
            log.info("[${old.tag}] 🔄 דילוג על רענון — יש שליחה פתוחה")
            return RefreshResult.Skipped
        }
        if (!wants(old.usage, now)) return RefreshResult.Skipped

        val memBefore = memory()
        facts.memoryBefore = memBefore
        facts.workHours = String.format(java.util.Locale.ROOT, "%.2f", old.usage.workMs / 3_600_000.0)
        facts.handled = old.usage.handled
        log.info("[${old.tag}] 🔄 רענון — סיבה: $reason | ${old.usage.describe(now)} | זיכרון לפני: $memBefore")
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

        // The old instance is really Closed and no new one exists yet: the only moment the message db may be reset.
        val backup = maybeResetDb(old, id, onStep, facts)

        val (fresh, openFail) = reopen(old, id, onStep)
        if (fresh == null) return openFail
        log.info("[${fresh.tag}] 🔄 נסגר אחרי $closedSec שנ', נפתח מחדש")

        if (awaitReadyFor(fresh, onStep)) return finishReady(fresh, id, onStep, facts, now)
        if (backup == null) {
            log.warn("[${fresh.tag}] 🔄 לא חזר ל-Ready תוך 5 דק'")
            return RefreshResult.Failed
        }

        // Not Ready after a db reset: close the new instance, put the old db back and open again.
        log.warn("[${fresh.tag}] 🔄 לא חזר ל-Ready תוך 5 דק' אחרי איפוס — מחזיר את מסד ההודעות מהגיבוי")
        fresh.setRefreshStep("סוגר")
        if (!fresh.closeForRefresh(CLOSE_WAIT_MS)) {
            fresh.setRefreshStep(null)
            reportStuck(fresh.tag, id)
            return RefreshResult.Stuck
        }
        fresh.setRefreshStep(null)
        // Nothing is open on the directory now (a real Closed), so the files can be moved back.
        val restored = try {
            DbReset.restore(dirFor(id), backup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        facts.dbReset = "rolled_back"
        facts.resetEvent = "rolled_back"
        if (restored) log.warn("[${old.tag}] 🔄 מסד ההודעות הוחזר מהגיבוי")
        else log.error("[${old.tag}] 🔄 החזרת מסד ההודעות מהגיבוי לא הושלמה — מה שנשאר נמצא ב-${backup.absolutePath}")
        if (shuttingDown) {
            _clients.value = _clients.value - id
            log.info("[${old.tag}] 🔄 התוכנה נסגרת — לא נפתח מופע חדש")
            return RefreshResult.Skipped
        }
        val (again, againFail) = reopen(old, id, onStep)
        if (again == null) return againFail
        if (awaitReadyFor(again, onStep)) return finishReady(again, id, onStep, facts, now)
        log.warn("[${again.tag}] 🔄 לא חזר ל-Ready תוך 5 דק' גם אחרי החזרת המסד")
        return RefreshResult.Failed
    }

    /**
     * Resets [old]'s message db when [DbReset.shouldReset] says so (a user account whose db.sqlite is big, at most once
     * per [DbReset.MIN_GAP_MS] in the whole app). Called only after [old] reported a real Closed and before a new
     * instance is created. Moves db.sqlite(+wal/shm) to a backup folder and empties files/; td.binlog is never touched.
     * Returns the backup folder, or null when nothing was reset.
     */
    private fun maybeResetDb(old: AccountClient, id: String, onStep: (String) -> Unit, facts: RefreshFacts): File? {
        val dir = dirFor(id)
        return try {
            val dbBytes = File(dir, "db/db.sqlite").length() // measured before anything moves
            facts.dbSizeMbBefore = dbBytes / MB
            val at = System.currentTimeMillis()
            if (!DbReset.shouldReset(old.account.isBot, dbBytes, DbReset.readLast(rootDir), at)) return null
            safeStep { onStep("🔄 רענון: מאפס את מסד ההודעות של ${old.tag}") }
            val backup = DbReset.backup(dir, at)
            if (backup == null) {
                facts.resetEvent = "skipped_rename_failed"
                log.warn("[${old.tag}] 🔄 איפוס מסד ההודעות בוטל — העברת הקבצים לגיבוי נכשלה (הכל הוחזר למקומו)")
                return null
            }
            facts.dbReset = "true"
            facts.resetEvent = "ok"
            try {
                DbReset.writeLast(rootDir, at)
            } catch (e: Exception) {
                log.warn("[${old.tag}] 🔄 שמירת זמן האיפוס נכשלה: ${e.message ?: e::class.simpleName}")
            }
            try {
                DbReset.emptyFiles(dir)
            } catch (e: Exception) {
                log.warn("[${old.tag}] 🔄 ריקון תיקיית הקבצים נכשל: ${e.message ?: e::class.simpleName}")
            }
            log.info("[${old.tag}] 🔄 מסד ההודעות אופס (${dbBytes / MB} MB) — גיבוי ב-${backup.absolutePath}, יימחק אחרי 24 שעות")
            backup
        } catch (e: Exception) {
            log.warn("[${old.tag}] 🔄 איפוס מסד ההודעות נכשל: ${e.message ?: e::class.simpleName}")
            null
        }
    }

    /**
     * Creates and starts a new instance for [id] (the caller made sure nothing is open on its directory) and puts it in
     * the map. On failure returns (null, result): Stuck when a half-made instance did not close (it stays in the map so
     * nothing opens another), otherwise Failed with the account dropped.
     */
    private suspend fun reopen(old: AccountClient, id: String, onStep: (String) -> Unit): Pair<AccountClient?, RefreshResult> {
        var created: AccountClient? = null
        return try {
            AccountClient(old.account, dirFor(id), log, old.chatCacheSnapshot()).also {
                created = it
                it.setRefreshStep("פותח מחדש")
                safeStep { onStep("🔄 רענון: פותח מחדש את ${old.tag}") }
                it.start()
                _clients.value = _clients.value + (id to it)
            } to RefreshResult.Done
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
                return null to RefreshResult.Stuck
            }
            // Nothing is open on the directory any more, so dropping the account is safe.
            _clients.value = _clients.value - id
            log.error("[${old.tag}] 🔄 פתיחה מחדש נכשלה — החשבון יחזור אחרי הפעלה מחדש של התוכנה או שינוי בהגדרות החשבון")
            null to RefreshResult.Failed
        }
    }

    private suspend fun awaitReadyFor(fresh: AccountClient, onStep: (String) -> Unit): Boolean {
        fresh.setRefreshStep("ממתין לחיבור")
        safeStep { onStep("🔄 רענון: ממתין לחיבור ${fresh.tag}") }
        return try {
            withTimeoutOrNull(READY_WAIT_MS) { fresh.awaitReady() } != null
        } finally {
            fresh.setRefreshStep(null)
        }
    }

    /** After Ready: cleans storage when the instance is quiet (a failure never changes the result) and returns Done. */
    private suspend fun finishReady(
        fresh: AccountClient, id: String, onStep: (String) -> Unit, facts: RefreshFacts, startedAt: Long,
    ): RefreshResult {
        facts.memoryAfterOpen = memory()
        // A new instance: the cleaning age counts from now, unless the cleaning below succeeds.
        lastOptimizeAt.remove(id)
        if (fresh.isQuiet()) {
            safeStep { onStep("🔄 רענון: מנקה אחסון (${fresh.tag})") }
            cleanStorage(fresh, id, System.currentTimeMillis())?.let {
                facts.optimizeDeletedFiles = it.first
                facts.optimizeDeletedMb = it.second
            }
        }
        log.success("[${fresh.tag}] 🔄 רענון הושלם ב-${(System.currentTimeMillis() - startedAt) / 1000} שנ' (Ready)")
        return RefreshResult.Done
    }

    /**
     * Runs [AccountClient.optimizeStorage] (up to 2 minutes). Returns (deleted files, deleted MB) or null on a failure,
     * which is only logged. The caller holds [mutex] and checked that [c] is quiet and no job uses it.
     */
    private suspend fun cleanStorage(c: AccountClient, id: String, at: Long): Pair<Int, Long>? {
        return try {
            val r = withTimeoutOrNull(OPTIMIZE_WAIT_MS) { c.optimizeStorage() }
            when {
                r == null -> {
                    log.warn("[${c.tag}] 🧹 ניקוי אחסון לא הסתיים תוך 2 דק'")
                    null
                }
                r.isFailure -> {
                    log.warn("[${c.tag}] 🧹 ניקוי אחסון נכשל: ${r.exceptionOrNull()?.message}")
                    null
                }
                else -> {
                    val st = r.getOrThrow()
                    lastOptimizeAt[id] = at
                    log.info("[${c.tag}] 🧹 ניקוי אחסון — נמחקו ${st.count} קבצים (${st.size / MB} MB)")
                    st.count to st.size / MB
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("[${c.tag}] 🧹 ניקוי אחסון נכשל: ${e.message ?: e::class.simpleName}")
            null
        }
    }

    // ── Daily maintenance of idle accounts ──

    /** When each account's storage was last cleaned (in memory; a missing entry counts from the instance's creation). */
    private val lastOptimizeAt = ConcurrentHashMap<String, Long>()

    /** Idle refreshes begun by [maintenanceTick] (for tests). */
    internal val idleRefreshStarts = AtomicInteger()

    /**
     * Every [IdleRefresh.TICK_MS] (first after [IdleRefresh.FIRST_MS]): refreshes an idle account whose instance is 24
     * hours old, otherwise cleans its storage once a day, and deletes db-reset backups older than 24 hours.
     * [isBusy] is JobManager's "a job (or an export) uses this account".
     */
    fun startMaintenance(
        scope: CoroutineScope,
        isBusy: (String) -> Boolean,
        now: () -> Long = System::currentTimeMillis,
    ): Job = scope.launch {
        delay(IdleRefresh.FIRST_MS)
        while (isActive) {
            try {
                maintenanceTick(isBusy, now())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("🔧 תחזוקה נכשלה: ${e.message ?: e::class.simpleName}")
            }
            delay(IdleRefresh.TICK_MS)
        }
    }

    /** One maintenance round. [ids] is for tests only. Never throws except a cancellation. */
    internal suspend fun maintenanceTick(
        isBusy: (String) -> Boolean,
        now: Long,
        ids: Collection<String> = _clients.value.keys.toList(),
    ) {
        if (shuttingDown) return
        for (id in ids) {
            try {
                maintainOne(id, isBusy, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("[${_clients.value[id]?.tag ?: id}] 🔧 תחזוקה נכשלה: ${e.message ?: e::class.simpleName}")
            }
        }
        try {
            File(rootDir, "tdlib").listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                val n = DbReset.purgeOldBackups(dir, now)
                if (n > 0) log.info("[${_clients.value[dir.name]?.tag ?: dir.name}] 🔧 נמחקו $n גיבויים ישנים של מסד ההודעות")
            }
        } catch (e: Exception) {
            log.warn("🔧 מחיקת גיבויים ישנים נכשלה: ${e.message ?: e::class.simpleName}")
        }
    }

    private suspend fun maintainOne(id: String, isBusy: (String) -> Boolean, now: Long) {
        if (gate.inProgress(id) || gate.isStuck(id) || isBusy(id)) return
        val c = _clients.value[id] ?: return
        if (!c.isReady) return
        if (now - c.usage.createdAt >= IdleRefresh.AGE_MS) {
            if (beginRefresh(listOf(id)).isEmpty()) return
            idleRefreshStarts.incrementAndGet()
            runRefresh(listOf(id), "חשבון פנוי 24 שעות", isBusy, RefreshPolicy::notFresh)
            return
        }
        val last = lastOptimizeAt[id] ?: c.usage.createdAt
        if (now - last < StorageClean.GAP_MS) return
        mutex.withLock {
            // Checked again under the mutex: no refresh, sync, logout or purge can replace the instance meanwhile.
            val cur = _clients.value[id]
            if (cur !== c || !cur.isReady || gate.inProgress(id) || gate.isStuck(id) || isBusy(id) || !cur.isQuiet()) {
                return@withLock
            }
            cleanStorage(cur, id, now)
        }
    }

    private fun reportStuck(tag: String, id: String) {
        log.error("[$tag] 🔄 החשבון לא נסגר תוך 10 דק' — לא נפתח מופע חדש; לא ינסה שוב עד הפעלה מחדש")
        SentryOnce.message("refresh-stuck|$id", "refresh stuck: account did not close", SentryLevel.WARNING)
    }

    private companion object {
        const val CLOSE_WAIT_MS = 600_000L
        const val READY_WAIT_MS = 300_000L
        const val OPTIMIZE_WAIT_MS = 120_000L
        const val MB = 1_048_576L
    }
}
