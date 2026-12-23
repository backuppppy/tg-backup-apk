package org.tgbackup.app.engine

import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.tgbackup.app.data.Store
import org.tgbackup.app.tg.serverId
import org.tgbackup.app.export.ExportManager
import org.tgbackup.app.tg.AccountManager
import org.tgbackup.app.tg.AccountUsage
import org.tgbackup.app.tg.RefreshPolicy
import org.tgbackup.app.tg.RefreshResult
import org.tgbackup.app.tg.notFresh
import org.tgbackup.app.tg.caughtUpDue
import org.tgbackup.app.tg.periodicDue
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job as CoJob

data class JobStatus(
    val running: Boolean = false,
    val paused: Boolean = false,
    val phase: String = "",
    val lastId: Long = 0,
    val sourceChatId: Long = 0,
    val sourceTitle: String = "",
    val isProtected: Boolean = false,
    val copied: Int = 0,
    val failed: Int = 0,
    /** Last message delivered to the target in this run (server id). */
    val targetChatId: Long = 0,
    val lastTargetId: Long = 0,
    /** Messages copied over all runs (Progress.copiedTotal, plus this run's copies as they happen). */
    val copiedTotal: Long = 0,
    /** Saved run time; while running, the time since [runningSince] comes on top of it. */
    val runMillis: Long = 0,
    /** Epoch ms since which the job runs without the time being in [runMillis]; 0 when stopped or paused. */
    val runningSince: Long = 0,
    /** Server id of the source's newest message; 0 = not known yet. */
    val latestId: Long = 0,
) {
    /** The last handled message in the source. */
    val lastLink: String? get() = messageLink(sourceChatId, lastId)

    /** The newest message in the source. */
    val latestLink: String? get() = messageLink(sourceChatId, latestId)

    /** The last message copied into the target. */
    val lastTargetLink: String? get() = messageLink(targetChatId, lastTargetId)

    private fun messageLink(chatId: Long, messageId: Long): String? {
        if (messageId <= 0 || chatId == 0L) return null
        val internal = if (chatId <= -1_000_000_000_000L) -chatId - 1_000_000_000_000L else return null
        return "https://t.me/c/$internal/$messageId"
    }
}

class JobManager(
    private val store: Store,
    private val accounts: AccountManager,
    private val log: LogBus,
    private val scope: CoroutineScope,
    /** How often a running job's run time is written to its progress. */
    private val runTick: Long = 10_000,
    /** How often a running job reads its source's latest id again (refreshLatest): every ten minutes. */
    private val latestTick: Long = 600_000,
    /** At a run's start, how long to wait before reading the latest id again when the read failed. */
    private val latestRetry: Long = 20_000,
    /** The wall clock of the run time; a test moves it by hand. */
    private val wallClock: () -> Long = System::currentTimeMillis,
    /** The least time between two reads of the source's latest id that a position past it starts. */
    private val passRefreshGap: Long = 60_000,
    /** The most of one clock segment that counts as run time: anything longer is the PC asleep. */
    private val maxSegment: Long = MAX_TICKS_PER_SEGMENT * runTick,
    /** After a stop, how long to wait before the job's accounts that no other job uses are refreshed. */
    private val refreshDelay: Long = 60_000,
    private val exports: () -> ExportManager,
) {
    private val _statuses = MutableStateFlow<Map<String, JobStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, JobStatus>> = _statuses.asStateFlow()

    val anyRunning: StateFlow<Boolean> = _statuses
        .map { m -> m.values.any { it.running } }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val running = ConcurrentHashMap<String, CoJob>()

    /** Every run not completed yet, with its job: the current ones and stopped ones still cancelling. */
    private val live = ConcurrentHashMap<CoJob, String>()

    /** Registers [run] as a live (not completed) run of [jobId], for a test of a run that cancels slowly. */
    internal fun addLiveRunForTest(run: CoJob, jobId: String) {
        live[run] = jobId
        run.invokeOnCompletion { live.remove(run) }
    }

    /** [latestTick], for a test of its default. */
    internal val latestTickMs: Long get() = latestTick

    /** What a running job does every [latestTick] and when its position passes the latest id; a test replaces it. */
    internal var periodicRefresh: suspend (String) -> Long? = { refreshLatest(it) }

    /** Per job: when its last position-triggered read of the latest id began (wallClock), and which are in flight. */
    private val passReadAt = ConcurrentHashMap<String, Long>()
    private val passReading = ConcurrentHashMap.newKeySet<String>()
    private val pauseFlags = ConcurrentHashMap<String, MutableStateFlow<Boolean>>()

    /** Refreshes accounts already begun by [beginAccounts]; a test replaces it. */
    internal var refreshAccounts: suspend (List<String>, String) -> Unit = { ids, reason -> accounts.runRefresh(ids, reason, ::isAccountBusy) }

    /**
     * True when a running job (or a run still cancelling) uses account [id]: the same check as the one that opens a
     * refresh after a stop, so a refresh queued behind others is skipped once a user start takes its account.
     */
    private fun isAccountBusy(id: String): Boolean = synchronized(clockLock) {
        store.config.value.jobs.any { (isRunning(it.id) || live.containsValue(it.id)) && id in it.accountIds }
    }

    /**
     * True when [id] is used by a job or an export. Takes only [clockLock] and the export state, never the account
     * manager's mutex, so the maintenance loop can call it from inside that mutex.
     */
    fun accountInUse(id: String): Boolean =
        isAccountBusy(id) || exports().running.value?.accountId == id || exports().isLoggingIn(id)

    /** Opens a refresh for each account that can have one; returns those. A test replaces it. */
    internal var beginAccounts: (List<String>) -> List<String> = { accounts.beginRefresh(it) }

    /**
     * Refreshes the running job [jobId]'s accounts, already begun by [beginAccounts], at its safe point. The job itself
     * holds them (another job's start is refused on them), so none is busy. A test replaces it.
     */
    internal var refreshPeriodic: suspend (String, List<String>, String) -> Map<String, RefreshResult> = { jobId, ids, reason ->
        accounts.runRefresh(ids, reason, isBusy = { false }, wants = RefreshPolicy::notFresh, onStep = { step ->
            // Under the account manager's mutex: only the card. A stopped or deleted job's card is not touched.
            if (isRunning(jobId) && jobId in _statuses.value) setStatus(jobId) { it.copy(phase = step) }
        })
    }

    /** Running jobs whose accounts are to be refreshed at the next safe point (12 work hours). */
    internal val refreshWanted: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Per job: when its last periodic refresh was tried (or given up); in memory only. */
    internal val periodicAttemptAt = ConcurrentHashMap<String, Long>()

    /** Per job: why it is in [refreshWanted]; [PERIODIC_REASON] when absent. */
    internal val refreshReason = ConcurrentHashMap<String, String>()

    /** Per job: since when it is in [refreshWanted] without its safe point having come. */
    private val wantedSince = ConcurrentHashMap<String, Long>()

    /** Per running job: its run's [RunMemory] (what its last safe point saw, for the give-up line). */
    internal val runMemories = ConcurrentHashMap<String, RunMemory>()

    /** Per job: when its periodic refresh ended, until its first copy after it (one log line). */
    private val resumeSince = ConcurrentHashMap<String, Long>()

    /**
     * [ids] without the accounts whose refresh got stuck: their old client stays in the map but never gets ready again,
     * and a runner would wait for it forever. Each one is logged once per run ([warned] is the run's).
     */
    internal fun skipStuck(label: String, ids: List<String>, warned: MutableSet<String>): List<String> = ids.filter { id ->
        if (!accounts.gate.isStuck(id)) return@filter true
        if (warned.add(id)) {
            log.warn("[$label] 🔄 החשבון ${accounts[id]?.tag?.ifBlank { null } ?: id} תקוע מאז רענון — המשימה ממשיכה בלעדיו עד הפעלה מחדש של התוכנה")
        }
        false
    }

    /** Called at the head of each round of a run, before its runner; a test throws [RefreshPoint] here as a runner would. */
    internal var beforeRunner: suspend (String) -> Unit = {}

    /** The configured accounts a round judges ([roundDecision]), by the job's account ids; a test hands its own (no TDLib). */
    internal var roundAccounts: (List<String>) -> List<org.tgbackup.app.data.Account> = { ids -> ids.mapNotNull { accounts[it]?.account } }

    /** Jobs whose accounts have a refresh scheduled after a stop (one at a time per job). */
    private val refreshPending = ConcurrentHashMap.newKeySet<String>()

    /** A run's clock: since when its time is not in Progress.runMillis yet. */
    private class Segment(val run: CoJob, val since: Long)

    /**
     * Per running, unpaused job: its current run's segment. A run touches only its own segment, so a run that
     * ends after a newer one started (stop, then a quick start) cannot stop the newer one's clock.
     */
    private val runSegments = ConcurrentHashMap<String, Segment>()
    /** Guards the run clocks and which run is the current one of a job ([running]). */
    private val clockLock = Any()

    init {
        // Show saved progress for idle jobs as well.
        store.config.value.jobs.forEach { j -> showSavedProgress(j.id) }
        // A job that stopped by itself keeps its reason on the card after the app restarts.
        store.config.value.stopReasons.forEach { (id, reason) ->
            if (store.config.value.jobs.any { it.id == id }) setStatus(id) { it.copy(phase = reason) }
        }
    }

    /** Shows the saved position and run totals of [jobId] in its status. */
    fun showSavedProgress(jobId: String) = synchronized(clockLock) {
        // runMillis and runningSince together: a clock flush between them would count its segment twice.
        val p = store.progress(jobId)
        val since = runSegments[jobId]?.since ?: 0
        setStatus(jobId) {
            it.copy(
                lastId = p.lastId, copiedTotal = p.copiedTotal, runMillis = p.runMillis, latestId = p.latestId,
                runningSince = since,
                // After a restart the source's chat is known from the saved progress, so the numbers are links.
                sourceChatId = if (it.sourceChatId == 0L) p.sourceId else it.sourceChatId,
            )
        }
    }

    /**
     * Adds the time since the current run segment began to Progress.runMillis. With [goOn] the clock keeps
     * running from now; otherwise it stops (pause, stop). Does nothing while the clock is stopped, or when
     * [run] is given and the segment is another run's.
     */
    private fun flushRunTime(jobId: String, goOn: Boolean, run: CoJob? = null) = synchronized(clockLock) {
        val seg = runSegments[jobId] ?: return@synchronized
        if (run != null && seg.run !== run) return@synchronized
        val now = wallClock()
        // The clock writes every runTick, so a longer segment means the PC slept (or the program was frozen)
        // in between: that time is not run time. At most two ticks of it count (the part before the sleep is unknown).
        val counted = (now - seg.since).coerceIn(0, maxSegment)
        val job = store.config.value.jobs.firstOrNull { it.id == jobId }
        job?.accountIds?.forEach { accounts[it]?.usage?.addWork(counted) }
        if (goOn && job != null) {
            val clients = job.accountIds.mapNotNull { accounts[it] }
            runCatching { periodicTick(jobId, job.name.ifBlank { job.id }, clients.map { it.usage }, clients.map { it.tag }, now, clients.map { it.account.id }) }
                .onFailure { e -> log.warn("[$jobId] 🔄 בדיקת רענון נכשלה: ${e.message}") }
        }
        store.saveProgress(jobId) { it.copy(runMillis = it.runMillis + counted) }
        if (goOn) runSegments[jobId] = Segment(seg.run, now) else runSegments.remove(jobId)
        val total = store.progress(jobId).runMillis
        setStatus(jobId) { it.copy(runMillis = total, runningSince = if (goOn) now else 0) }
    }

    /**
     * The running job's periodic check, on each clock tick: a flag that found no safe point in [WANTED_GIVE_UP_MS] is
     * dropped (tried again after the back-off); otherwise the job is flagged once one of its accounts did 12 hours of
     * work. An account whose refresh got stuck (by [ids], index for index with [usages]) never counts: it cannot be
     * refreshed until the program restarts, and each flag rebuilds the runner. Returns true when it flagged the job now.
     */
    internal fun periodicTick(
        jobId: String, label: String, usages: List<AccountUsage>, tags: List<String>, now: Long, ids: List<String>? = null,
    ): Boolean {
        if (jobId in refreshWanted) {
            val since = wantedSince.getOrPut(jobId) { now }
            if (now - since >= WANTED_GIVE_UP_MS) {
                refreshWanted.remove(jobId)
                wantedSince.remove(jobId)
                refreshReason.remove(jobId)
                periodicAttemptAt[jobId] = now
                val m = runMemories[jobId]
                val (kind, detail) = noSafePointDetail(since, m?.safePointAt ?: 0L, m?.safePointBlock, now)
                log.warn("[$label] 🔄 רענון בוטל — לא נמצאה נקודה בטוחה תוך שעתיים; ינסה שוב בעוד 30 דק' — $detail")
                // The log turns over in a few hours: Sentry keeps the reason (once per version, job and kind).
                runCatching {
                    SentryOnce.message("refresh-no-safe-point|$jobId|$kind", "Refresh found no safe point in 2 hours: $kind", SentryLevel.WARNING) { s ->
                        s.setTag("job", label)
                        s.setExtra("detail", detail)
                    }
                }
            }
            return false
        }
        // One of its accounts is in a refresh (e.g. after another job's stop): its usage is about to start over.
        if (ids != null && ids.any { accounts.gate.inProgress(it) }) return false
        val counted = if (ids == null) usages else usages.filterIndexed { i, _ -> !accounts.gate.isStuck(ids[i]) }
        val lastAttempt = periodicAttemptAt[jobId] ?: 0
        val reason = when {
            RefreshPolicy.periodicDue(counted, now, lastAttempt) -> PERIODIC_REASON
            // The phase without the "waiting for the safe point" suffix (a flagged job never gets here).
            _statuses.value[jobId]?.phase?.startsWith(CAUGHT_UP_PHASE) == true &&
                RefreshPolicy.caughtUpDue(counted, now, lastAttempt) -> CAUGHT_UP_REASON
            // Settings → מטמון: an account's message db alone reached the limit; the refresh resets it.
            ids != null && cacheDue(jobId, ids, now, lastAttempt) -> CACHE_REASON
            else -> return false
        }
        wantedSince[jobId] = now
        refreshReason[jobId] = reason
        refreshWanted.add(jobId)
        log.info("[$label] 🔄 רענון נדרש — סיבה: $reason | חשבונות: ${tags.joinToString()}")
        return true
    }

    /** Per job: when [cacheDue] last looked at its accounts' message dbs (it reads files: once in 5 minutes). */
    private val cacheCheckedAt = ConcurrentHashMap<String, Long>()

    /** Whether one of [ids] (stuck ones never count) has a message db to reset for the cache limit, after the back-off. */
    private fun cacheDue(jobId: String, ids: List<String>, now: Long, lastAttempt: Long): Boolean {
        if (lastAttempt != 0L && now - lastAttempt < RefreshPolicy.PERIODIC_BACKOFF_MS) return false
        if (now - (cacheCheckedAt[jobId] ?: 0L) < CACHE_CHECK_MS) return false
        cacheCheckedAt[jobId] = now
        return ids.any { !accounts.gate.isStuck(it) && accounts.dbResetDue(it, now) }
    }

    /** Drops [jobId]'s periodic refresh state of the run (not [periodicAttemptAt]). */
    private fun clearRefreshWanted(jobId: String) {
        refreshWanted.remove(jobId)
        wantedSince.remove(jobId)
        refreshReason.remove(jobId)
        resumeSince.remove(jobId)
    }

    /**
     * At [jobId]'s safe point (its runner left with [RefreshPoint]): refreshes its accounts and lets its loop go on
     * with a new runner. Nothing of the job's progress, counters, clock or settings changes; a stop or a delete during
     * the refresh ends the run here (the refresh of each account still finishes, see AccountManager.runRefresh).
     */
    internal suspend fun refreshAtSafePoint(jobId: String, label: String, accountIds: List<String>, memory: RunMemory? = null) {
        val t0 = wallClock()
        val reason = refreshReason[jobId] ?: PERIODIC_REASON
        // From here on the safe point came: the flag and the give-up timer are done with, and the clock's check does
        // not flag the job again during the refresh (its accounts still have their old usage).
        refreshWanted.remove(jobId)
        wantedSince.remove(jobId)
        periodicAttemptAt[jobId] = t0
        log.info("[$label] 🔄 זיכרון לפני רענון: ${runCatching { accounts.memorySample() }.getOrElse { "?" }}")
        var anyDone = false
        try {
            val begun = synchronized(clockLock) { beginAccounts(accountIds) }
            if (begun.isNotEmpty()) anyDone = refreshPeriodic(jobId, begun, reason).values.any { it == RefreshResult.Done }
        } finally {
            periodicAttemptAt[jobId] = wallClock()
            refreshWanted.remove(jobId)
            wantedSince.remove(jobId)
            refreshReason.remove(jobId)
        }
        // A stop or a delete during the refresh: the run ends without "going on".
        currentCoroutineContext().ensureActive()
        // A caught-up bot probes the new instance in full again.
        memory?.lastBotProbeAt = 0
        if (jobId in _statuses.value) {
            val phase = if (pauseFlags[jobId]?.value == true) "מושהה" else "🔄 רענון: ממשיך…"
            setStatus(jobId) { it.copy(phase = phase) }
        }
        if (!anyDone) {
            log.info("[$label] 🔄 אין חשבון שהתרענן — ממשיך")
            return
        }
        val secs = (wallClock() - t0) / 1000
        log.info("[$label] 🔄 רענון הושלם ב-$secs שנ' — ממשיך מהודעה ${store.progress(jobId).lastId}")
        resumeSince[jobId] = wallClock()
    }

    private fun startClock(jobId: String, run: CoJob) = synchronized(clockLock) {
        // A segment left by an older run is added first, so its time is not lost.
        flushRunTime(jobId, goOn = false)
        val now = wallClock()
        runSegments[jobId] = Segment(run, now)
        setStatus(jobId) { it.copy(runningSince = now) }
    }

    /** [run] ended: when it is still [jobId]'s current run, its clock stops and the job shows as stopped. */
    private fun finishRun(jobId: String, run: CoJob) = synchronized(clockLock) {
        if (!running.remove(jobId, run)) return@synchronized
        clearRefreshWanted(jobId)
        // A completion handler must not throw; a failed write must not leave the job shown running.
        runCatching { flushRunTime(jobId, goOn = false, run = run) }.onFailure { e ->
            log.error("[$jobId] שמירת זמן הריצה נכשלה: ${e.message}")
            if (runSegments[jobId]?.run === run) runSegments.remove(jobId)
        }
        // A job forgotten while it stopped keeps no status.
        if (jobId in _statuses.value) {
            val phase = store.config.value.stopReasons[jobId] ?: "עצור"
            setStatus(jobId) { it.copy(running = false, paused = false, phase = phase, runningSince = 0) }
            runCatching { showSavedProgress(jobId) }.onFailure { e -> log.error("[$jobId] ${e.message}") }
        }
    }

    private fun setStatus(id: String, transform: (JobStatus) -> JobStatus) =
        _statuses.update { it + (id to transform(it[id] ?: JobStatus())) }

    /** From the run's registration (before it is started) until a stop is asked; a cancelling run is not running. */
    fun isRunning(id: String) = running[id]?.let { !it.isCancelled && !it.isCompleted } == true

    /** Starts a job. Returns an error message, or null when started. */
    fun start(jobId: String): String? {
        if (isRunning(jobId)) return "המשימה כבר פועלת"
        val cfg = store.config.value
        val job = cfg.jobs.firstOrNull { it.id == jobId } ?: return "המשימה לא נמצאה"
        if (job.source.isBlank() || job.target.isBlank()) return "חסר מקור או יעד"
        if (job.accountIds.isEmpty()) return "לא נבחרו חשבונות למשימה"
        // A "בלי הורדה" job with bots only is refused, not started to fail every 15 s (other jobs may run with bots only).
        botRule(cfg.accounts.filter { it.id in job.accountIds }, job.viaTakeout)?.let { return it }
        val busy = cfg.jobs.filter { it.id != jobId && isRunning(it.id) }
            .flatMap { other -> other.accountIds.intersect(job.accountIds.toSet()) }
        if (busy.isNotEmpty()) {
            val names = busy.mapNotNull { id -> cfg.accounts.firstOrNull { it.id == id }?.name }
            return "החשבון ${names.joinToString()} כבר עובד במשימה אחרת"
        }

        // A start by the user clears the reason the job last stopped by itself.
        store.updateConfig { it.copy(autoResume = it.autoResume + jobId, stopReasons = it.stopReasons - jobId) }
        val paused = pauseFlags.getOrPut(jobId) { MutableStateFlow(false) }
        paused.value = false

        // Started only once it is the job's current run, so its end knows whether it still is.
        val run = scope.launch(start = CoroutineStart.LAZY) { runJob(jobId, paused) }
        synchronized(clockLock) {
            live[run] = jobId
            running[jobId] = run
            setStatus(jobId) { it.copy(running = true, paused = false, phase = "מתחיל…", copied = 0, failed = 0) }
            showSavedProgress(jobId)
            startClock(jobId, run)
        }
        // Also when it is cancelled before it was dispatched, which skips its body and its finally.
        run.invokeOnCompletion {
            try {
                finishRun(jobId, run)
            } finally {
                live.remove(run)
            }
        }
        run.start()
        return null
    }

    private suspend fun CoroutineScope.runJob(jobId: String, paused: MutableStateFlow<Boolean>) {
        val self = coroutineContext[CoJob]!!
        // Time spent in FLOOD_WAIT, retries and waiting for an account counts: the job is running.
        val clock = scope.launch {
            while (isActive) {
                delay(runTick)
                flushRunTime(jobId, goOn = true, run = self)
            }
        }
        // The newest id of the source while the job runs (a caught-up ordered loop reads it as well).
        val latestClock = scope.launch {
            suspend fun read(): Boolean = try {
                periodicRefresh(jobId) != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("[$jobId] קריאת ID אחרון נכשלה: ${e.message}")
                false
            }
            // Every run reads it at its start: a saved one may be stale (below the position it only follows the
            // position). The accounts may still be connecting, so a failed read is tried again a few times.
            for (attempt in 1..START_LATEST_TRIES) {
                if (running[jobId] !== self || read()) break
                if (attempt < START_LATEST_TRIES) delay(latestRetry)
            }
            while (isActive) {
                delay(latestTick)
                if (running[jobId] !== self) break
                read()
            }
        }
        // Limits, FloodWaits and hot accounts outlive each runner the loop builds (a restart, a refresh).
        val memory = RunMemory()
        runMemories[jobId] = memory
        // Stuck accounts already logged in this run.
        val stuckWarned = HashSet<String>()
        // "All the job's accounts are stuck" already logged in this run.
        var allStuckWarned = false
        try {
            while (isActive) {
                val current = store.config.value.jobs.firstOrNull { it.id == jobId } ?: break
                val label = current.name.ifBlank { current.id }
                try {
                    beforeRunner(jobId)
                    // Right after process start the account clients may still be spinning up.
                    withTimeoutOrNull(10_000) {
                        accounts.clients.first { m -> current.accountIds.any { it in m } }
                    }
                    // An account being refreshed has its client closed and reopened: the run takes it only after.
                    if (current.accountIds.any { accounts.gate.inProgress(it) }) {
                        setStatus(jobId) { it.copy(phase = "🔄 ממתין לרענון החשבונות…") }
                        log.info("[$label] 🔄 ממתין לסיום רענון החשבונות")
                    }
                    accounts.awaitIdle(current.accountIds)
                    // Regular accounts first: the first one reads the source (with bots only, a bot reads it).
                    val all = current.accountIds.mapNotNull { accounts[it] }
                    val usable = skipStuck(label, current.accountIds, stuckWarned).toSet()
                    val decision = roundDecision(roundAccounts(current.accountIds), usable, current.viaTakeout)
                    // A rule a restart cannot fix (bots only in "בלי הורדה") stops the job with its reason.
                    if (decision.stop != null) {
                        stopFor(jobId, label, decision.stop)
                        break
                    }
                    // Nobody left, or only bots in "בלי הורדה" once the stuck accounts are out: only a restart of the
                    // program frees them. The run waits quietly and looks again (no error loop, no Sentry, never a stop).
                    if (decision.allStuck) {
                        if (!allStuckWarned) {
                            allStuckWarned = true
                            log.warn("[$label] ⏸ כל החשבונות של המשימה תקועים מאז רענון — ממתין; יחזור אחרי הפעלה מחדש של התוכנה")
                        }
                        setStatus(jobId) { it.copy(phase = ALL_STUCK_PHASE) }
                        delay(ALL_STUCK_WAIT_MS)
                        continue
                    }
                    decision.error?.let { error(it) }
                    val clients = all.filter { it.account.id in usable }.sortedBy { it.account.isBot }
                    log.info("[$label] מתחיל…")
                    val clearStartFrom = {
                        store.updateConfig { c ->
                            c.copy(jobs = c.jobs.map { if (it.id == jobId) it.copy(startFromId = 0) else it })
                        }
                    }
                    if (current.viaTakeout) {
                        TakeoutJobRunner(
                            job = current,
                            accounts = clients,
                            exports = exports(),
                            store = store,
                            log = log,
                            paused = paused,
                            report = reporter(jobId),
                            clearStartFrom = clearStartFrom,
                            memory = memory,
                            refreshWanted = { jobId in refreshWanted },
                        ).run()
                    } else {
                        JobRunner(
                            job = current,
                            accounts = clients,
                            store = store,
                            log = log,
                            paused = paused,
                            report = reporter(jobId),
                            clearStartFrom = clearStartFrom,
                            memory = memory,
                            refreshWanted = { jobId in refreshWanted },
                        ).run()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RefreshPoint) {
                    // The runner left at a safe point: refresh the job's accounts, then the loop builds a new runner.
                    // A failed refresh does not end the run either: the next runner is built as usual.
                    try {
                        refreshAtSafePoint(jobId, label, current.accountIds, memory)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        SentryOnce.exception("periodic-refresh|$jobId|${e::class.java.name}|${e.message}", e) { s -> s.setTag("job", label) }
                        log.error("[$label] 🔄 רענון נכשל: ${e.message ?: e::class.simpleName} — ממשיך")
                    }
                } catch (e: SenderCannotPost) {
                    // A restart cannot give the sender the right to post: the job stops with the reason.
                    stopFor(jobId, label, e.reason)
                    break
                } catch (e: NoSenderSeesSource) {
                    // No bot of the job finds the source or the target: a restart would not either.
                    stopFor(jobId, label, e.reason)
                    break
                } catch (e: Throwable) {
                    SentryOnce.exception("job-crash|$jobId|${e::class.java.name}|${e.message}", e) { s -> s.setTag("job", label) }
                    log.error("[$label] ${e.message ?: e::class.simpleName} — מפעיל מחדש בעוד 15 שנ'")
                    setStatus(jobId) { it.copy(phase = "שגיאה — מפעיל מחדש בעוד 15 שנ'") }
                    delay(15_000)
                }
            }
        } finally {
            clock.cancel()
            latestClock.cancel()
            runMemories.remove(jobId, memory)
        }
    }

    /**
     * The run stops by itself with [reason] on the card (saved, so it is shown after a restart as well), and is not
     * resumed at the next start of the app. The caller ends the run.
     */
    internal fun stopFor(jobId: String, label: String, reason: String) {
        log.error("[$label] נעצרה: $reason")
        store.updateConfig {
            it.copy(autoResume = it.autoResume - jobId, stopReasons = it.stopReasons + (jobId to "⛔ נעצרה: $reason"))
        }
    }

    internal fun reporter(jobId: String) = object : JobReporter {
        override fun phase(text: String) {
            val shown = if (jobId in refreshWanted) text + WANTED_SUFFIX else text
            setStatus(jobId) { it.copy(phase = shown) }
        }
        override fun position(lastId: Long) {
            setStatus(jobId) { it.copy(lastId = lastId) }
            // The ordered loops read the latest id only once they caught up: a handled message past it is newer.
            if (lastId > (_statuses.value[jobId]?.latestId ?: 0)) {
                // The position is only the fallback: the source is read for the real latest id (saveRefreshed keeps
                // the higher of the two), one read at a time and at most once per passRefreshGap.
                saveLatest(jobId, lastId)
                refreshPastPosition(jobId)
            }
        }
        // The runner adds it to Progress.copiedTotal with the message's position.
        override fun copied() {
            setStatus(jobId) { it.copy(copied = it.copied + 1, copiedTotal = it.copiedTotal + 1) }
            resumeSince.remove(jobId)?.let { since ->
                val label = store.config.value.jobs.firstOrNull { it.id == jobId }?.let { j -> j.name.ifBlank { j.id } } ?: jobId
                log.info("[$label] 🔄 חזרה לפעילות — הועתקה הודעה ראשונה אחרי ${(wallClock() - since) / 1000} שנ'")
            }
        }
        // A source whose newest messages were deleted reads below the position: the position stays the floor,
        // so latest and position do not swap the value (and write the progress) on every round.
        override fun latest(id: Long) = saveLatest(jobId, maxOf(id, _statuses.value[jobId]?.lastId ?: 0))
        override fun delivered(chatId: Long, serverId: Long) =
            setStatus(jobId) { it.copy(targetChatId = chatId, lastTargetId = serverId) }
        override fun failed() = setStatus(jobId) { it.copy(failed = it.failed + 1) }
        override fun sourceInfo(chatId: Long, title: String, isProtected: Boolean) =
            setStatus(jobId) { it.copy(sourceChatId = chatId, sourceTitle = title, isProtected = isProtected) }
    }

    private fun refreshPastPosition(jobId: String) {
        val now = wallClock()
        val last = passReadAt[jobId]
        if (last != null && now - last < passRefreshGap) return
        if (!passReading.add(jobId)) return
        passReadAt[jobId] = now
        scope.launch {
            try {
                periodicRefresh(jobId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("[$jobId] קריאת ID אחרון נכשלה: ${e.message}")
            } finally {
                passReading.remove(jobId)
            }
        }
    }

    /**
     * Waits until no run of [id] is left, a stopped one still cancelling included. Returns false when
     * [timeoutMs] passed first (a run that was not stopped never ends by itself).
     */
    suspend fun awaitStopped(id: String, timeoutMs: Long = 10_000): Boolean = withTimeoutOrNull(timeoutMs) {
        while (true) {
            val left = live.filterValues { it == id }.keys
            if (left.isEmpty()) break
            left.forEach { it.join() }
            // Its completion handler drops it from [live] right after it completed.
            if (left.any { live.containsKey(it) }) delay(5)
        }
        true
    } ?: false

    fun stop(jobId: String) {
        // Read before anything changes: a forget after the job left the config has no accounts to refresh.
        val accountIds = store.config.value.jobs.firstOrNull { it.id == jobId }?.accountIds.orEmpty()
        // The runs this stop ends (a stopped one still cancelling included): the refresh waits for these only.
        val stoppedRuns = live.filterValues { it == jobId }.keys.toList()
        val hadRun = running[jobId] != null || stoppedRuns.isNotEmpty()
        store.updateConfig { it.copy(autoResume = it.autoResume - jobId) }
        clearRefreshWanted(jobId)
        running[jobId]?.let { run ->
            // The time up to now is the run's; a new run may start before this one's finally runs.
            flushRunTime(jobId, goOn = false, run = run)
            run.cancel()
        }
        if (hadRun && accountIds.isNotEmpty()) {
            scheduleRefreshAfterStop(jobId, accountIds, (stoppedRuns + listOfNotNull(running[jobId])).distinct())
        }
        log.warn("[$jobId] נעצר")
    }

    /**
     * Once [stoppedRuns] (the runs of [jobId] the stop ended) completed and [refreshDelay] passed, refreshes those of [accountIds] that no running job uses.
     * The check and the opening of the refreshes are under [clockLock], where start() registers a run: a run
     * registered before is seen as busy, one registered after finds the refresh open and waits for it (runJob).
     * A run still cancelling (in [live]) keeps its job's accounts busy as well.
     */
    private fun scheduleRefreshAfterStop(jobId: String, accountIds: List<String>, stoppedRuns: List<CoJob>) {
        if (!refreshPending.add(jobId)) return
        scope.launch {
            var begun = emptyList<String>()
            try {
                // Only the stopped runs: a new run of the same job started meanwhile is seen as busy below.
                if (withTimeoutOrNull(600_000) { stoppedRuns.forEach { it.join() } } == null) {
                    log.warn("[$jobId] 🔄 רענון אחרי עצירה בוטל: הריצה לא הסתיימה")
                    return@launch
                }
                delay(refreshDelay)
                begun = synchronized(clockLock) {
                    val busy = store.config.value.jobs.filter { isRunning(it.id) || live.containsValue(it.id) }.flatMap { it.accountIds }.toSet()
                    beginAccounts(accountIds.distinct().filter { it !in busy })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("🔄 רענון אחרי עצירה נכשל: ${e.message ?: e::class.simpleName}")
                return@launch
            } finally {
                refreshPending.remove(jobId)
            }
            if (begun.isEmpty()) return@launch
            try {
                refreshAccounts(begun, "עצירת משימה")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("🔄 רענון אחרי עצירה נכשל: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    fun pause(jobId: String) {
        if (!isRunning(jobId)) return
        pauseFlags[jobId]?.value = true
        setStatus(jobId) { it.copy(paused = true, phase = "מושהה") }
        // Paused time is not run time.
        flushRunTime(jobId, goOn = false)
    }

    fun resume(jobId: String) {
        pauseFlags[jobId]?.value = false
        setStatus(jobId) { it.copy(paused = false, phase = "ממשיך…") }
        synchronized(clockLock) {
            val run = running[jobId]
            if (run != null && run.isActive && !runSegments.containsKey(jobId)) startClock(jobId, run)
        }
    }

    fun startAll(): List<String> = store.config.value.jobs.filter { !isRunning(it.id) }.mapNotNull { j ->
        start(j.id)?.let { "${j.name.ifBlank { j.id }}: $it" }
    }

    fun pauseAll() = store.config.value.jobs.forEach { pause(it.id) }

    fun resumeAll() = store.config.value.jobs.forEach { if (isRunning(it.id)) resume(it.id) }

    fun stopAll() = store.config.value.jobs.forEach { if (isRunning(it.id)) stop(it.id) }

    /** A full reset: the position and the run totals (copied, run time, latest id). */
    fun resetProgress(jobId: String) = synchronized(clockLock) {
        store.clearProgress(jobId)
        // The chats shown belong to the old position (an edited job may have a new source): no links into them.
        setStatus(jobId) { it.copy(sourceChatId = 0, sourceTitle = "", targetChatId = 0, lastTargetId = 0) }
        // A running clock starts over from now.
        runSegments[jobId]?.let { runSegments[jobId] = Segment(it.run, wallClock()) }
        showSavedProgress(jobId)
    }

    /** Forgets a job that was already removed from the config (so nothing saves its progress again). */
    fun forget(jobId: String) {
        // Its clock must not write the progress back after it is cleared.
        synchronized(clockLock) { runSegments.remove(jobId) }
        stop(jobId)
        clearRefreshWanted(jobId)
        store.updateConfig { it.copy(stopReasons = it.stopReasons - jobId) }
        synchronized(clockLock) {
            store.clearProgress(jobId)
            _statuses.update { it - jobId }
        }
    }

    /** Saves [id] as the source's latest id, only while [jobId] is in the config (a deleted job gets none). */
    private fun saveLatest(jobId: String, id: Long) = synchronized(clockLock) {
        if (id <= 0 || store.config.value.jobs.none { it.id == jobId }) return@synchronized
        if (store.progress(jobId).latestId != id) store.saveProgress(jobId) { it.copy(latestId = id) }
        setStatus(jobId) { it.copy(latestId = id) }
    }

    /**
     * Reads the server id of the newest message in [jobId]'s source through one of its logged-in accounts,
     * without starting the job, and saves it (Progress.latestId). Both runners find the source with
     * TDLib's resolveChat on the job's first account, so any logged-in account of the job can read it.
     * Returns the saved id, or null when no account of the job is logged in, the source cannot be read, or the
     * job was deleted or got another source meanwhile.
     */
    suspend fun refreshLatest(jobId: String): Long? {
        // One read per job at a time: a caller that comes while one runs gets null (its loop tries again later).
        if (!latestReading.add(jobId)) return null
        try {
            return readLatest(jobId)
        } finally {
            latestReading.remove(jobId)
        }
    }

    /** Jobs whose latest id [refreshLatest] is reading now. */
    private val latestReading = ConcurrentHashMap.newKeySet<String>()

    /** The read behind [refreshLatest]; a test replaces it. */
    internal var readLatest: suspend (String) -> Long? = { readLatestNow(it) }

    private suspend fun readLatestNow(jobId: String): Long? {
        val job = store.config.value.jobs.firstOrNull { it.id == jobId } ?: return null
        // The source as it was when the read began: a result for it is not the latest id of a source set since.
        val source = job.source
        if (source.isBlank()) return null
        // A regular account first: it reads the newest id from memory; a bot has to probe for it.
        val ac = job.accountIds.mapNotNull { accounts[it] }.sortedBy { it.account.isBot }.firstOrNull { it.isReady } ?: return null
        // Its client is being closed and reopened: not read now (the caller's loop tries again later).
        if (accounts.gate.inProgress(ac.account.id)) return null
        if (!refreshMayRead(isRunning(jobId), ac.account.isBot)) return null
        var chatId = 0L
        var chatTitle = ""
        val latest = try {
            withTimeoutOrNull(30_000) {
                val chat = ac.resolveChat(source).getOrNull() ?: return@withTimeoutOrNull null
                chatId = chat.id
                chatTitle = chat.title
                ac.latestServerId(chat.id, floor = store.progress(jobId).let { maxOf(it.lastId, it.latestId) }, maxReads = 80, waitFlood = false)?.takeIf { it > 0 } ?: chat.lastMessage?.id?.serverId()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        } ?: return null
        return saveRefreshed(jobId, source, latest, chatId, chatTitle)
    }

    /**
     * Saves [id], read by a refresh for [source], as [jobId]'s latest id: the higher of it and the saved one (a run
     * may have reported a newer one while the refresh read). Nothing is saved when the job was deleted or its
     * source is no longer [source]. Returns the saved latest id, or null when nothing was saved.
     */
    internal fun saveRefreshed(
        jobId: String,
        source: String,
        id: Long,
        /** The source's chat, as the refresh found it: a stopped job's card links its numbers into it. */
        chatId: Long = 0,
        chatTitle: String = "",
    ): Long? = synchronized(clockLock) {
        if (id <= 0) return@synchronized null
        val job = store.config.value.jobs.firstOrNull { it.id == jobId } ?: return@synchronized null
        if (job.source != source) return@synchronized null
        if (chatId != 0L) {
            setStatus(jobId) { it.copy(sourceChatId = chatId, sourceTitle = chatTitle.ifBlank { it.sourceTitle }) }
        }
        val best = maxOf(store.progress(jobId).latestId, id)
        saveLatest(jobId, best)
        best
    }

    /** Restarts jobs that were running before the process died. Safe to call repeatedly. */
    fun restore() {
        store.config.value.autoResume.forEach { id ->
            if (!isRunning(id) && store.config.value.jobs.any { it.id == id }) start(id)
        }
    }
}

/** The most of one clock segment that counts as run time, in run ticks: anything longer is the PC asleep. */
private const val MAX_TICKS_PER_SEGMENT = 2

/**
 * What a run's round does with its accounts: stop for a rule ([stop]), fail and restart ([error]), wait quietly because
 * every account it could use is stuck since a refresh ([allStuck]), or go on (none of them).
 */
internal data class RoundDecision(val stop: String? = null, val error: String? = null, val allStuck: Boolean = false)

/**
 * The rule that stops a job is judged on all its configured accounts ([all]); the stuck ones (not in [usable]) are
 * left out only after it, so a stuck account never stops a job: with nobody (or only bots in "בלי הורדה") left, the
 * round waits ([RoundDecision.allStuck]).
 */
internal fun roundDecision(all: List<org.tgbackup.app.data.Account>, usable: Set<String>, viaTakeout: Boolean): RoundDecision {
    if (all.isEmpty()) return RoundDecision(error = "אף אחד מהחשבונות של המשימה לא מוגדר עם API ID")
    botRule(all, viaTakeout)?.let { return RoundDecision(stop = it) }
    val left = all.filter { it.id in usable }
    if (left.isEmpty() || botRule(left, viaTakeout) != null) return RoundDecision(allStuck = true)
    return RoundDecision()
}

/** The card's phase while every account a job could use is stuck since a refresh. */
internal const val ALL_STUCK_PHASE = "⏸ כל החשבונות תקועים — יחזור אחרי הפעלה מחדש של התוכנה"

/** How long a run whose accounts are all stuck waits before it looks again. */
private const val ALL_STUCK_WAIT_MS = 600_000L

/** The reason of a running job's refresh, in the log and in AccountManager.runRefresh. */
private const val PERIODIC_REASON = "12 שעות עבודה"
private const val CAUGHT_UP_REASON = "מעודכן אחרי 5,000 הודעות"
private const val CACHE_REASON = "מסד ההודעות עבר את מגבלת המטמון"
private const val CACHE_CHECK_MS = 300_000L
private const val CAUGHT_UP_PHASE = "מעודכן"

/** Added to the card's phase while a refresh waits for the job's safe point. */
private const val WANTED_SUFFIX = " · 🔄 רענון ממתין לנקודה בטוחה"

/** A flag that found no safe point in this long is dropped; the back-off then applies. */
private const val WANTED_GIVE_UP_MS = 7_200_000L

/** How many times a run tries to read its source's latest id at its start (every latestRetry). */
private const val START_LATEST_TRIES = 6

/**
 * Whether refreshLatest may read the latest id with an account: not with a bot while the job runs. A bot has to probe
 * for it (many reads), and the running job's own bot already reports it (JobReporter.latest); two probes at once are
 * what got 429s.
 */
internal fun refreshMayRead(jobRunning: Boolean, isBot: Boolean): Boolean = !(jobRunning && isBot)
