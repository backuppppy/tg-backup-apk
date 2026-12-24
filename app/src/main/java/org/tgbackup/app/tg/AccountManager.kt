package org.tgbackup.app.tg

import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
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
import dev.g000sha256.tdl.dto.Chat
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

    /** Settings → מטמון: how much media and message db each account may keep (the app sets it from its config). */
    @Volatile
    var cacheLimitMb: Long = CacheLimit.DEFAULT_MB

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
        val oldChats = old.chatCacheSnapshot()
        val backup = maybeResetDb(old, id, onStep, facts)

        // After a reset TDLib no longer knows the chats (their access hashes went with db.sqlite): the new instance
        // finds them again itself instead of trusting the old Chat objects.
        val (fresh, openFail) = reopen(old, id, onStep, if (backup == null) oldChats else emptyMap())
        if (fresh == null) return openFail
        log.info("[${fresh.tag}] 🔄 נסגר אחרי $closedSec שנ', נפתח מחדש")

        val ready = awaitReadyFor(fresh, onStep)
        if (ready && backup == null) return finishReady(fresh, id, onStep, facts, now)
        if (!ready && backup == null) {
            log.warn("[${fresh.tag}] 🔄 לא חזר ל-Ready תוך 5 דק'")
            return RefreshResult.Failed
        }
        backup!!
        if (ready) {
            val missing = warmUp(fresh, oldChats.values.map { it.id }.distinct(), onStep)
            if (missing == 0) return finishReady(fresh, id, onStep, facts, now)
            log.warn("[${fresh.tag}] 🔄 אחרי איפוס לא נמצאו $missing צ'אטים — מחזיר את המסד מהגיבוי")
        } else {
            log.warn("[${fresh.tag}] 🔄 לא חזר ל-Ready תוך 5 דק' אחרי איפוס — מחזיר את מסד ההודעות מהגיבוי")
        }

        // Close the new instance, put the old db back and open again.
        fresh.setRefreshStep("סוגר")
        if (!fresh.closeForRefresh(CLOSE_WAIT_MS)) {
            fresh.setRefreshStep(null)
            reportStuck(fresh.tag, id)
            return RefreshResult.Stuck
        }
        fresh.setRefreshStep(null)
        // Nothing is open on the directory now (a real Closed), so the files can be moved back.
        val restored = try {
            DbReset.restore(dirFor(id), backup, note = { log.error("[${old.tag}] 🔄 $it") })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        facts.dbReset = "rolled_back"
        facts.resetEvent = "rolled_back"
        markRolledBack(old.tag, id)
        if (restored) log.warn("[${old.tag}] 🔄 מסד ההודעות הוחזר מהגיבוי")
        else log.error("[${old.tag}] 🔄 החזרת מסד ההודעות מהגיבוי לא הושלמה — מה שנשאר נמצא ב-${backup.absolutePath}")
        if (shuttingDown) {
            _clients.value = _clients.value - id
            log.info("[${old.tag}] 🔄 התוכנה נסגרת — לא נפתח מופע חדש")
            return RefreshResult.Skipped
        }
        // A restored db knows the old chats again; an emptied one (restore failed) does not.
        val (again, againFail) = reopen(old, id, onStep, if (restored) oldChats else emptyMap())
        if (again == null) return againFail
        if (awaitReadyFor(again, onStep)) return finishReady(again, id, onStep, facts, now)
        log.warn("[${again.tag}] 🔄 לא חזר ל-Ready תוך 5 דק' גם אחרי החזרת המסד")
        return RefreshResult.Failed
    }

    /**
     * After a db reset and Ready: makes sure the new instance knows every chat the old one had resolved (see
     * [AccountClient.ensureKnown]), within [WARM_UP_MS]. Returns how many are still unknown (all of them on a timeout
     * or an error).
     */
    private suspend fun warmUp(fresh: AccountClient, chatIds: List<Long>, onStep: (String) -> Unit): Int {
        if (chatIds.isEmpty()) return 0
        fresh.setRefreshStep("מאתר ערוצים")
        safeStep { onStep("🔄 רענון: מאתר מחדש ערוצים של ${fresh.tag}") }
        return try {
            withTimeoutOrNull(WARM_UP_MS) { fresh.ensureKnown(chatIds) }?.size ?: chatIds.size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("[${fresh.tag}] 🔄 איתור הערוצים אחרי איפוס נכשל: ${e.message ?: e::class.simpleName}")
            chatIds.size
        } finally {
            fresh.setRefreshStep(null)
        }
    }

    /** When each account's reset was last rolled back, kept also in memory (a failed write must not allow a new reset). */
    private val rolledBackAt = ConcurrentHashMap<String, Long>()

    /** Each account's last db reset, kept also in memory (a failed stamp write must not lift its 24-hour gap). */
    private val lastResetAt = ConcurrentHashMap<String, Long>()

    private fun markRolledBack(tag: String, id: String) {
        val at = System.currentTimeMillis()
        rolledBackAt[id] = at
        try {
            DbReset.writeRolledBack(dirFor(id), at)
        } catch (e: Exception) {
            log.warn("[$tag] 🔄 שמירת זמן ההחזרה מהגיבוי נכשלה: ${e.message ?: e::class.simpleName}")
        }
    }

    /**
     * Resets [old]'s message db when [DbReset.shouldReset] says so (a user account whose db.sqlite is big, at most once
     * per [DbReset.ACCOUNT_GAP_MS] for that account; the caller holds [mutex], so two resets never overlap). Called only after [old] reported a real Closed and before a new
     * instance is created. Moves db.sqlite(+wal/shm) to a backup folder and empties files/; td.binlog is never touched.
     * Returns the backup folder, or null when nothing was reset.
     */
    private fun maybeResetDb(old: AccountClient, id: String, onStep: (String) -> Unit, facts: RefreshFacts): File? {
        val dir = dirFor(id)
        return try {
            val dbBytes = File(dir, "db/db.sqlite").length() // measured before anything moves
            facts.dbSizeMbBefore = dbBytes / MB
            val at = System.currentTimeMillis()
            val last = maxOf(DbReset.readLast(dir), lastResetAt[id] ?: 0L)
            val rolledBack = maxOf(DbReset.readRolledBack(dir), rolledBackAt[id] ?: 0L)
            if (!DbReset.shouldReset(old.account.isBot, dbBytes, CacheLimit.bytes(cacheLimitMb), last, at, rolledBack)) return null
            safeStep { onStep("🔄 רענון: מאפס את מסד ההודעות של ${old.tag}") }
            val backup = DbReset.backup(dir, at, note = { log.error("[${old.tag}] 🔄 $it") })
            if (backup == null) {
                // Not tried again for a day (in memory): the cache limit's refresh would otherwise come back every 30 minutes.
                lastResetAt[id] = at
                facts.resetEvent = "skipped_rename_failed"
                log.warn("[${old.tag}] 🔄 איפוס מסד ההודעות בוטל — העברת הקבצים לגיבוי נכשלה (הכל הוחזר למקומו)")
                return null
            }
            facts.dbReset = "true"
            facts.resetEvent = "ok"
            lastResetAt[id] = at
            try {
                DbReset.writeLast(dir, at)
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
     * the map, with [chats] as its chat cache. On failure returns (null, result): Stuck when a half-made instance did not close (it stays in the map so
     * nothing opens another), otherwise Failed with the account dropped.
     */
    private suspend fun reopen(
        old: AccountClient, id: String, onStep: (String) -> Unit, chats: Map<String, Chat>,
    ): Pair<AccountClient?, RefreshResult> {
        var created: AccountClient? = null
        return try {
            AccountClient(old.account, dirFor(id), log, chats).also {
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
                facts.optimizeDeletedMb = it.second / MB
            }
        }
        log.success("[${fresh.tag}] 🔄 רענון הושלם ב-${(System.currentTimeMillis() - startedAt) / 1000} שנ' (Ready)")
        return RefreshResult.Done
    }

    /**
     * Runs [AccountClient.optimizeStorage] and waits for TDLib's answer up to [OPTIMIZE_WAIT_MS] (30 minutes; logged
     * once after 2): a job must not start while TDLib still deletes files. Returns (deleted files, deleted bytes) or null
     * on a failure, which is only logged. The caller holds [mutex] and an open [gate] entry for [id], and checked
     * that [c] is quiet and no job uses it.
     */
    private suspend fun cleanStorage(
        c: AccountClient, id: String, at: Long,
        size: Long = Long.MAX_VALUE, ttl: Int = StorageClean.TTL_S, what: String = "ניקוי אחסון",
    ): Pair<Int, Long>? {
        return try {
            val r = coroutineScope {
                val slow = launch {
                    delay(OPTIMIZE_SLOW_MS)
                    log.warn("[${c.tag}] 🧹 $what עדיין רץ אחרי 2 דק' — ממתין לסיומו (עד 30 דק')")
                }
                try {
                    withTimeoutOrNull(OPTIMIZE_WAIT_MS) { c.optimizeStorage(size, ttl) }
                } finally {
                    slow.cancel()
                }
            }
            when {
                r == null -> {
                    log.warn("[${c.tag}] 🧹 $what לא הסתיים תוך 30 דק'")
                    null
                }
                r.isFailure -> {
                    log.warn("[${c.tag}] 🧹 $what נכשל: ${r.exceptionOrNull()?.message}")
                    null
                }
                else -> {
                    val st = r.getOrThrow()
                    lastOptimizeAt[id] = at
                    log.info("[${c.tag}] 🧹 $what — נמחקו ${st.count} קבצים (${st.size / MB} MB)")
                    st.count to st.size
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("[${c.tag}] 🧹 $what נכשל: ${e.message ?: e::class.simpleName}")
            null
        }
    }

    // ── Settings → מטמון ──

    /**
     * Each account's cache on disk now, largest first, and the whole data folder (IO, and a walk of every file: call off
     * the main thread).
     */
    fun cacheReport(): CacheReport = CacheReport(
        limitMb = CacheLimit.clampMb(cacheLimitMb),
        accounts = _clients.value.map { (id, c) ->
            val dir = dirFor(id)
            AccountCache(id, c.tag, c.account.isBot, CacheMeasure.media(dir), CacheMeasure.db(dir), CacheMeasure.backups(dir))
        }.sortedByDescending { it.totalBytes },
        diskBytes = CacheMeasure.all(rootDir),
    )

    /**
     * Whether [id]'s message db alone reached the cache limit and may be reset now (the same rule as the reset itself):
     * a running job then refreshes its accounts at a safe point, so the reset does not wait for a stop.
     */
    fun dbResetDue(id: String, now: Long = System.currentTimeMillis()): Boolean {
        val c = _clients.value[id] ?: return false
        if (c.account.isBot || gate.isStuck(id)) return false
        val dir = dirFor(id)
        val last = maxOf(DbReset.readLast(dir), lastResetAt[id] ?: 0L)
        val rolledBack = maxOf(DbReset.readRolledBack(dir), rolledBackAt[id] ?: 0L)
        return DbReset.shouldReset(false, CacheMeasure.db(dir), CacheLimit.bytes(cacheLimitMb), last, now, rolledBack)
    }

    private val _cacheClean = MutableStateFlow(CacheCleanState())

    /** "נקה מטמון עכשיו" as it goes: the account in hand, how many are done and how much was freed so far. */
    val cacheClean: StateFlow<CacheCleanState> = _cacheClean.asStateFlow()

    /**
     * "נקה מטמון עכשיו": deletes every account's media (files used in the last 2 hours stay, so a running job keeps its
     * file). The message db and td.binlog stay. Only accounts with media to delete (at least [CacheClean.MIN_BYTES] in
     * `files/`) are cleaned: with none, it ends at once and says so. An account in a refresh, stuck, or not connected is
     * skipped. Reports itself in [cacheClean] after each account (TDLib deletes an account's files in one call and tells
     * nothing meanwhile). A second call while one runs does nothing. Returns the final state.
     */
    suspend fun cleanCacheNow(now: () -> Long = System::currentTimeMillis): CacheCleanState {
        synchronized(_cacheClean) {
            if (_cacheClean.value.running) return _cacheClean.value
            _cacheClean.value = CacheCleanState(running = true, startedAt = now())
        }
        // An account with no media is not asked to delete: TDLib would only find nothing.
        val ids = try {
            _clients.value.keys.filter { CacheClean.worthCleaning(CacheMeasure.media(dirFor(it))) }
        } catch (e: Throwable) {
            _cacheClean.value = CacheCleanState(finishedAt = now())
            throw e
        }
        if (ids.isEmpty()) {
            val s = CacheCleanState(finishedAt = now())
            _cacheClean.value = s
            log.info("🧹 ניקוי מטמון לפי בקשה — אין מה למחוק (אין קבצי מדיה באף חשבון)")
            return s
        }
        _cacheClean.value = _cacheClean.value.copy(total = ids.size)
        try {
            for (id in ids) {
                val c = _clients.value[id]
                _cacheClean.value = _cacheClean.value.copy(current = c?.tag ?: id)
                val freed = if (c == null || !c.isReady || gate.inProgress(id) || gate.isStuck(id)) {
                    null
                } else {
                    cleanStorage(c, id, now(), size = 0, ttl = 0, what = "ניקוי מטמון")
                }
                _cacheClean.value = _cacheClean.value.let { s ->
                    s.copy(
                        done = s.done + 1,
                        files = s.files + (freed?.first ?: 0),
                        freedBytes = s.freedBytes + (freed?.second ?: 0L),
                        accounts = s.accounts + CacheCleanAccount(c?.tag ?: id, freed?.second ?: 0L, skipped = freed == null),
                    )
                }
            }
        } finally {
            _cacheClean.value = _cacheClean.value.copy(running = false, current = null, finishedAt = now())
        }
        val s = _cacheClean.value
        log.info("🧹 ניקוי מטמון לפי בקשה — נמחקו ${s.files} קבצים (${formatBytes(s.freedBytes)})")
        return s
    }

    /** When each account's media was last checked against the cache limit (in memory). */
    private val limitCheckedAt = ConcurrentHashMap<String, Long>()

    /**
     * Keeps [id]'s media within the cache limit: when media and db together are over it, the oldest media goes until it
     * fits (files used in the last 2 hours stay). Also while a job uses the account: no send or download loses its file.
     * Checked at most once an hour per account. A message db over the limit is reset at its next refresh instead: a
     * job's, or for an idle account the maintenance's (see [IdleRefresh.reason]).
     */
    internal suspend fun enforceLimit(id: String, now: Long) {
        if (now - (limitCheckedAt[id] ?: 0L) < LIMIT_CHECK_MS) return
        val c = _clients.value[id] ?: return
        if (!c.isReady || gate.inProgress(id) || gate.isStuck(id)) return
        limitCheckedAt[id] = now
        val dir = dirFor(id)
        val limit = CacheLimit.bytes(cacheLimitMb)
        val media = CacheMeasure.media(dir)
        val db = CacheMeasure.db(dir)
        if (!CacheLimit.mediaOver(limit, media, db)) return
        val target = CacheLimit.mediaTarget(limit, db)
        log.info("[${c.tag}] 🧹 המטמון (${formatBytes(media + db)}) מעל המגבלה (${formatBytes(limit)}) — מוחק מדיה ישנה עד ${formatBytes(target)}")
        cleanStorage(c, id, now, size = target, ttl = Int.MAX_VALUE, what = "ניקוי מטמון לפי המגבלה")
    }

    // ── Daily maintenance of idle accounts ──

    /** When each account's storage was last cleaned (in memory; a missing entry counts from the instance's creation). */
    private val lastOptimizeAt = ConcurrentHashMap<String, Long>()

    /** Idle refreshes begun by [maintenanceTick] (for tests). */
    internal val idleRefreshStarts = AtomicInteger()

    /**
     * Every [IdleRefresh.TICK_MS] (first after [IdleRefresh.FIRST_MS]): refreshes an idle account whose message db is
     * over the cache limit (and resets it) or whose instance is 24 hours old, otherwise cleans its storage once a day, and deletes db-reset backups older than 24 hours.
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
                enforceLimit(id, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("[${_clients.value[id]?.tag ?: id}] 🧹 בדיקת מגבלת המטמון נכשלה: ${e.message ?: e::class.simpleName}")
            }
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

    /** Until when maintenance leaves an account alone that had an open send (in memory). */
    private val notQuietUntil = ConcurrentHashMap<String, Long>()

    private suspend fun maintainOne(id: String, isBusy: (String) -> Boolean, now: Long) {
        if (gate.inProgress(id) || gate.isStuck(id) || isBusy(id)) return
        val c = _clients.value[id] ?: return
        if (!c.isReady) return
        // Not quiet: checked again only in an hour (every 10 minutes would log a skip 144 times a day).
        notQuietUntil[id]?.let { if (now < it) return else notQuietUntil.remove(id) }
        if (!c.isQuiet()) {
            notQuietUntil[id] = now + NOT_QUIET_RETRY_MS
            return
        }
        // A message db over the cache limit is reset in this refresh (the same reset, backup and roll-back as a job's).
        val reason = IdleRefresh.reason(dbResetDue(id, now), now - c.usage.createdAt)
        if (reason != null) {
            if (beginRefresh(listOf(id)).isEmpty()) return
            idleRefreshStarts.incrementAndGet()
            runRefresh(listOf(id), reason, isBusy, RefreshPolicy::notFresh)
            return
        }
        val last = lastOptimizeAt[id] ?: c.usage.createdAt
        if (now - last < StorageClean.GAP_MS) return
        mutex.withLock {
            // An open gate entry while TDLib deletes files: a job's start, an export login and the periodic check wait.
            if (gate.begin(id) == null) return@withLock
            try {
                // Checked again under the mutex and the gate: no refresh, sync, logout or purge can replace the
                // instance meanwhile, and a job that started before the entry opened is seen here.
                val cur = _clients.value[id]
                if (cur !== c || !cur.isReady || gate.isStuck(id) || isBusy(id)) return@withLock
                if (!cur.isQuiet()) {
                    notQuietUntil[id] = now + NOT_QUIET_RETRY_MS
                    return@withLock
                }
                cleanStorage(cur, id, now)
            } finally {
                gate.finish(id, RefreshResult.Skipped)
            }
        }
    }

    private fun reportStuck(tag: String, id: String) {
        log.error("[$tag] 🔄 החשבון לא נסגר תוך 10 דק' — לא נפתח מופע חדש; לא ינסה שוב עד הפעלה מחדש")
        SentryOnce.message("refresh-stuck|$id", "refresh stuck: account did not close", SentryLevel.WARNING)
    }

    private companion object {
        const val CLOSE_WAIT_MS = 600_000L
        const val READY_WAIT_MS = 300_000L
        const val OPTIMIZE_WAIT_MS = 1_800_000L
        const val OPTIMIZE_SLOW_MS = 120_000L
        const val WARM_UP_MS = 600_000L
        const val NOT_QUIET_RETRY_MS = 3_600_000L
        const val LIMIT_CHECK_MS = 3_600_000L
        const val MB = 1_048_576L
    }
}
