package org.tgbackup.app.engine

import dev.g000sha256.tdl.dto.FormattedText
import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tgbackup.app.data.Job
import org.tgbackup.app.data.MediaType
import org.tgbackup.app.data.Progress
import org.tgbackup.app.data.Store
import org.tgbackup.app.export.ExportManager
import org.tgbackup.app.tg.AccountClient
import org.tgbackup.app.tg.SendOutcome
import org.tgbackup.app.tg.getOrNull
import org.tgbackup.app.tg.serverId
import org.tgbackup.copy.CopyKind
import org.tgbackup.copy.CopyPeer
import org.tgbackup.copy.TakeoutCopier
import org.tgbackup.copy.TakeoutDiagnostics
import org.tgbackup.copy.containsArabic
import org.tgbackup.mtproto.RpcError
import org.tgbackup.mtproto.tl.MTPDmessage
import kotlin.coroutines.coroutineContext
import java.io.File
import kotlin.random.Random

/** Media-type filter for messages read over MTProto (same meaning as [matches] for TDLib messages). */
fun CopyKind.matches(type: MediaType): Boolean {
    val fileLike = this == CopyKind.VIDEO || this == CopyKind.DOCUMENT || this == CopyKind.AUDIO ||
        this == CopyKind.ANIMATION || this == CopyKind.VOICE || this == CopyKind.ROUND
    return when (type) {
        MediaType.VIDEO_DOC -> fileLike
        MediaType.PHOTO -> this == CopyKind.PHOTO
        MediaType.ALL_MEDIA -> fileLike || this == CopyKind.PHOTO
        MediaType.TEXT -> this == CopyKind.TEXT
        MediaType.ALL -> true
        MediaType.VIDEO -> this == CopyKind.VIDEO || this == CopyKind.ANIMATION || this == CopyKind.ROUND
        MediaType.FILE -> this == CopyKind.DOCUMENT
        MediaType.MUSIC -> this == CopyKind.AUDIO
        MediaType.VOICE -> this == CopyKind.VOICE
    }
}

/**
 * Copies without downloading: reads the source through the account's export (takeout)
 * session and sends every file by reference. Works for protected and restricted
 * channels too. Supports multiple accounts in FAST mode; ORDERED mode uses the first
 * account only. Progress is shared with [JobRunner].
 *
 * Telegram still refuses some files of protected channels (CHAT_FORWARDS_RESTRICTED —
 * seen for files that came into the channel from elsewhere). Those messages fall back
 * to TDLib download + upload using the corresponding account, like [JobRunner].
 */
class TakeoutJobRunner(
    private val job: Job,
    private val accounts: List<AccountClient>,
    private val exports: ExportManager,
    private val store: Store,
    private val log: LogBus,
    private val paused: StateFlow<Boolean>,
    private val report: JobReporter,
    /** The per-minute limiters, kept across this job's runners (before [clearStartFrom]: callers pass that one as a trailing lambda). */
    private val memory: RunMemory = RunMemory(),
    /** Whether a refresh of the job's TDLib instances waits for a safe point (see [safePoint]). */
    private val refreshWanted: () -> Boolean = { false },
    private val clearStartFrom: () -> Unit,
) {
    private val tag = job.name.ifBlank { job.id }
    private val filter = job.contentFilter()
    /** Fast mode: the slice size of the wave in progress (for the diagnostics). */
    @Volatile private var waveChunk = DEFAULT_SLICE
    private val limiters = accounts.associate { it.account.id to memory.limiter(it.account.id, senderLimit(job.perMinuteLimit, it.account.isBot)) }
    /** The accounts with an export session: they read the source and send what the bots cannot. */
    private val regular = accounts.filter { !it.account.isBot }
    /** Bots that send ordinary messages in turns with the export session (see [TakeoutTurns]); set in [run]. */
    private var bots: List<AccountClient> = emptyList()
    private var sourceChatId = 0L
    private var targetChatId = 0L

    private inner class Worker(
        val account: AccountClient,
        val copier: TakeoutCopier,
        val src: CopyPeer,
        val dst: CopyPeer,
    )

    suspend fun run() = coroutineScope {
        for (ac in regular) {
            if (!ac.isReady) {
                report.phase("ממתין לחיבור החשבון ${ac.tag}")
                ac.awaitReady()
            }
        }
        report.phase("מאתר ערוצים")
        val source = regular[0].resolveChat(job.source).getOrThrow()
        val target = regular[0].resolveChat(job.target).getOrThrow()
        report.sourceInfo(source.id, source.title, source.hasProtectedContent)
        sourceChatId = source.id
        targetChatId = target.id
        // No openChat (see JobRunner): an opened chat kept every message read in TDLib's memory for the whole run.

        report.phase(if (regular.size > 1) "מחבר ${regular.size} סשני ייצוא" else "מחבר את סשן הייצוא")
        val workers = regular.map { ac ->
            val client = exports.copyClient(ac.account).getOrElse { e ->
                error("סשן הייצוא לא מחובר עבור ${ac.tag}: ${e.message}")
            }
            val copier = TakeoutCopier(client) { log.info("[${tag}·${ac.tag}] $it") }
            val peers = copier.resolve(listOf(bare(source.id), bare(target.id)))
            val src = peers[bare(source.id)] ?: error("ערוץ המקור לא נמצא בסשן הייצוא של ${ac.tag}")
            val dst = peers[bare(target.id)] ?: error("ערוץ היעד לא נמצא בסשן הייצוא של ${ac.tag}")
            Worker(ac, copier, src, dst)
        }

        try {
            // Inside the try: a stop while waiting for a bot still closes the export sessions.
            bots = helpingBots(workers[0].src.isNoForwards)
            if (job.startFromId > 0) {
                store.saveProgress(job.id) { Progress(lastId = job.startFromId - 1, viaTakeout = true, sourceId = source.id).withTotalsOf(it) }
                clearStartFrom()
                log.info("[$tag] מתחיל מהודעה ${job.startFromId}")
            } else {
                val existing = store.progress(job.id)
                val sourceChanged = TakeoutDiagnostics.sourceChanged(existing.sourceId, source.id)
                if (TakeoutDiagnostics.staleProgress(existing.lastId, existing.waveEnd, job.startFromId)) {
                    reportStale(TakeoutDiagnostics.staleReason(sourceChanged, existing.viaTakeout, existing.lastId), existing)
                }
                if (sourceChanged) {
                    store.saveProgress(job.id) { Progress(viaTakeout = true, sourceId = source.id).withTotalsOf(it) }
                    log.info("[$tag] מקור שונה (${existing.sourceId} → ${source.id}) — מאפס progress ומתחיל מההתחלה")
                    // The saved latest id may be the old source's (the desktop clears it on an edit and reads the
                    // new one); read the new source's now, the ordered loop reads it only once it caught up.
                    try {
                        report.latest(workers[0].copier.latestId(workers[0].src).toLong())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("[$tag] קריאת ID אחרון של המקור החדש נכשלה: ${e.message}")
                    }
                } else if (!existing.viaTakeout && existing.lastId > 0) {
                    store.saveProgress(job.id) { Progress(viaTakeout = true, sourceId = source.id).withTotalsOf(it) }
                    log.info("[$tag] מאפס progress ממצב רגיל (lastId=${existing.lastId}) — מתחיל מההתחלה")
                } else if (existing.sourceId == 0L) {
                    store.saveProgress(job.id) { it.copy(sourceId = source.id) }
                }
            }

            val fast = useFast(job.mode, regular.size, store.progress(job.id))
            val senders = if (bots.isEmpty()) "${regular.size} חשבונות" else "${regular.size} חשבונות + ${bots.size} בוטים"
            log.info(
                "[$tag] פעיל בלי הורדה (סשן ייצוא): ${workers[0].src.title} → ${workers[0].dst.title} | " +
                    "${job.contentLabel()} | $senders | ${if (fast) "מהיר" else "מסודר"}",
            )
            if (fast) runFast(workers) else loop(workers[0], newTurns())
        } finally {
            withContext(NonCancellable) { workers.forEach { it.copier.finish() } }
        }
    }

    // ── Ordered mode: first account only ──────────────────────────────────────

    private suspend fun loop(w: Worker, turns: TakeoutTurns) {
        var last = store.progress(job.id).lastId
        report.position(last)
        while (true) {
            coroutineContext.ensureActive()
            awaitNotPaused()
            // Safe: nothing runs beside this loop, and every message handled so far is saved (lastId).
            safePoint()
            report.phase("סורק הודעות אחרי $last")
            val batch = try {
                w.copier.historyAfter(w.src, last.toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcError) {
                if (e.type.startsWith("TAKEOUT_INIT_DELAY")) {
                    problem("init-delay", "waiting for Telegram to approve the export session (${e.type})", SentryLevel.INFO)
                    report.phase("ממתין לאישור הייצוא בטלגרם")
                    log.warn("[$tag] טלגרם מבקש לאשר את הייצוא — אשר בהודעת השירות של טלגרם, ממשיך אוטומטית אחרי האישור")
                    delay(60_000)
                    continue
                }
                problem("history|${e.type}", "reading history failed: ${e.code} ${e.type}", extras = mapOf("after_id" to last.toString()))
                log.error("[$tag] קריאת היסטוריה נכשלה: ${e.message}")
                report.phase("שגיאה — מנסה שוב")
                delay(15_000)
                continue
            } catch (e: Exception) {
                problem("history|${e.javaClass.simpleName}", "reading history failed: ${e.message}", extras = mapOf("after_id" to last.toString()))
                log.error("[$tag] קריאת היסטוריה נכשלה: ${e.message}")
                report.phase("שגיאת רשת — מנסה שוב")
                delay(15_000)
                continue
            }
            if (batch.isEmpty()) {
                val latest = try {
                    w.copier.latestId(w.src).toLong().also { report.latest(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem("latest|${e.javaClass.simpleName}", "reading the latest message id failed: ${e.message}")
                    log.error("[$tag] שגיאת רשת בקריאת ID אחרון: ${e.message}")
                    report.phase("שגיאת רשת — מנסה שוב")
                    delay(15_000)
                    continue
                }
                if (latest <= last) {
                    report.phase("מעודכן — ממתין להודעות חדשות")
                    delay(60_000)
                    continue
                }
                // Messages exist beyond 'last' but historyAfter returned nothing — gap of deleted ids.
                val next = minOf(last + 50, latest)
                last = next
                store.saveProgress(job.id) { it.copy(lastId = last, viaTakeout = true) }
                report.position(last)
                continue
            }
            for (m in batch) {
                coroutineContext.ensureActive()
                awaitNotPaused()
                val id = TakeoutCopier.idOf(m)
                var sent = 0
                if (m is MTPDmessage) {
                    val kind = TakeoutCopier.kindOf(m)
                    if (!filter.accepts(kind, TakeoutCopier.fileNameOf(m))) log.info("[$tag] דילוג על $id (לא תואם לסינון)")
                    else if (job.skipArabic && containsArabic(m.vmessage)) log.info("[$tag] דילוג על $id (ערבית)")
                    else if (send(w, turns, m)) sent = 1
                }
                last = id.toLong()
                store.saveProgress(job.id) { it.copy(lastId = last, viaTakeout = true, copiedTotal = it.copiedTotal + sent) }
                report.position(last)
            }
        }
    }

    // ── Fast mode: each account handles its own slice ──────────────────────────

    private suspend fun runFast(workers: List<Worker>) = coroutineScope {
        val n = workers.size
        // Each worker keeps its own turns; the bots are shared, and their limiters keep them under the bot limit.
        val turns = workers.map { newTurns() }
        var prevWaveEnd = 0L
        var fastStartSent = false
        while (true) {
            coroutineContext.ensureActive()
            awaitNotPaused()
            // Safe: the last wave's workers were all awaited, and each slice's position is saved (workerLast).
            safePoint()
            var p = store.progress(job.id)
            report.position(p.lastId)
            var latestKnown = 0L
            var latestError = ""
            val resumed = p.waveEnd > p.lastId
            // A new wave takes the size from the limit; a saved one keeps the size it was opened with.
            val chunk = if (resumed) waveSliceSize(p.waveChunk) else sliceSize(job.perMinuteLimit)
            waveChunk = chunk
            if (!resumed) {
                val latest = try {
                    workers[0].copier.latestId(workers[0].src).toLong().also { report.latest(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem("latest|${e.javaClass.simpleName}", "reading the latest message id failed: ${e.message}")
                    log.error("[$tag] שגיאת רשת — מנסה שוב")
                    report.phase("שגיאת רשת — מנסה שוב")
                    delay(30_000)
                    continue
                }
                if (latest <= p.lastId) {
                    report.phase("מעודכן — ממתין להודעות חדשות")
                    delay(60_000)
                    continue
                }
                // Jump past runs of missing ids (e.g. a channel whose first message is 34446) instead of
                // spending a whole wave on each empty slice.
                val next = try {
                    workers[0].copier.historyAfter(workers[0].src, p.lastId.toInt(), 1)
                        .firstOrNull()?.let { TakeoutCopier.idOf(it).toLong() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem("history|${e.javaClass.simpleName}", "reading history failed: ${e.message}", extras = mapOf("after_id" to p.lastId.toString()))
                    log.error("[$tag] שגיאת רשת — מנסה שוב")
                    report.phase("שגיאת רשת — מנסה שוב")
                    delay(30_000)
                    continue
                }
                val ws = next ?: (p.lastId + 1)
                if (ws > p.lastId + 1) log.info("[$tag] מדלג על IDs ריקים ${p.lastId + 1}–${ws - 1}")
                val we = minOf(ws + n * chunk - 1, latest)
                latestKnown = latest
                val jump = TakeoutDiagnostics.waveJump(p.lastId, ws)
                if (jump) {
                    // Deleted, or just not visible to this account? Ask another account and read the first id directly.
                    val probe = mutableMapOf<String, String>()
                    if (TakeoutDiagnostics.largeJump(p.lastId, ws, chunk)) {
                        val other = workers.getOrNull(1)
                        if (other != null) {
                            try {
                                probe["first_other_account"] = other.copier.historyAfter(other.src, p.lastId.toInt(), 1)
                                    .firstOrNull()?.let { TakeoutCopier.idOf(it).toString() } ?: "none"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                probe["first_other_account_error"] = e.message ?: e.javaClass.simpleName
                            }
                        }
                        try {
                            probe["by_id_exists"] = (workers[0].copier.reload(workers[0].src, (p.lastId + 1).toInt()) != null).toString()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            probe["by_id_error"] = e.message ?: e.javaClass.simpleName
                        }
                    }
                    problem(
                        "wave-jump|${ws / 100_000}", "wave opened past the last finished id", SentryLevel.WARNING,
                        mapOf(
                            "last_id" to p.lastId.toString(), "ws" to ws.toString(), "we" to we.toString(), "latest" to latest.toString(),
                            "prev_wave_end" to prevWaveEnd.toString(),
                        ) + probe,
                    )
                }
                if (TakeoutDiagnostics.waveGap(prevWaveEnd, ws) && !jump) {
                    anomaly("wave-gap", "", ws, we, 0, p.lastId, 0, 0, mapOf("ws" to ws.toString(), "prev_wave_end" to prevWaveEnd.toString()))
                }
                store.saveProgress(job.id) { it.copy(waveStart = ws, waveEnd = we, workerLast = emptyMap(), viaTakeout = true, waveChunk = chunk) }
                p = store.progress(job.id)
                log.info("[$tag] סבב חדש: הודעות $ws–$we (חלק של $chunk לחשבון)")
            } else {
                log.info("[$tag] ממשיך סבב קיים: ${p.waveStart}–${p.waveEnd}")
                if (!fastStartSent) {
                    try {
                        latestKnown = workers[0].copier.latestId(workers[0].src).toLong().also { report.latest(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        latestError = e.message ?: e.javaClass.simpleName
                    }
                }
                if (TakeoutDiagnostics.accountsChanged(p.waveStart, p.waveEnd, chunk, n)) {
                    anomaly(
                        "accounts-changed", "", p.waveStart, p.waveEnd, 0, p.lastId, 0, 0,
                        mapOf("workers" to n.toString(), "slices" to ((p.waveEnd - p.waveStart + chunk) / chunk).toString()),
                    )
                }
            }
            val wave = p
            report.phase("סבב ${wave.waveStart}–${wave.waveEnd}")
            val slices = TakeoutDiagnostics.slices(wave.waveStart, wave.waveEnd, n, chunk)
            log.info(
                "[$tag] סבב ${wave.waveStart}–${wave.waveEnd} | " +
                    slices.joinToString(", ") { "${workers[it.index % n].account.tag}: ${it.start}–${it.end}" },
            )
            if (!fastStartSent) {
                fastStartSent = true
                reportFastStart(workers, wave, slices, latestKnown, latestError, resumed)
            }
            // Slice k goes to worker k % n; a worker with more than one slice (a wave saved with more accounts) does
            // them one after the other. Progress is kept per slice, so a resumed slice starts where it stopped.
            val results = slices.groupBy { it.index % n }.map { (wi, mine) ->
                async { mine.map { sl -> sl to rangeWorker(sl.index, workers[wi], turns[wi], sl.start, sl.end, resumed) } }
            }.awaitAll().flatten()
            for ((sl, r) in results) {
                if (TakeoutDiagnostics.incompleteSlice(r.last, sl.end, r.endedNormally)) {
                    anomaly("incomplete-slice", workers[sl.index % n].account.tag, sl.start, sl.end, r.firstId, r.last, r.last, r.processed)
                }
            }
            prevWaveEnd = wave.waveEnd
            store.saveProgress(job.id) {
                it.copy(lastId = it.waveEnd, waveStart = 0, waveEnd = 0, workerLast = emptyMap(), viaTakeout = true, waveChunk = 0)
            }
            report.position(wave.waveEnd)
        }
    }

    /** What a slice worker did: its last id, the first id it received (0 = none), messages processed, and whether the loop ended normally (reached [re] or the tail is empty). */
    private class SliceResult(val last: Long, val firstId: Long, val processed: Int, val endedNormally: Boolean)

    private suspend fun rangeWorker(i: Int, w: Worker, turns: TakeoutTurns, rs: Long, re: Long, waveResumed: Boolean): SliceResult {
        var last = maxOf(rs - 1, store.progress(job.id).workerLast[i] ?: 0)
        var firstId = 0L
        var sent = 0
        var endedNormally = true
        val acc = w.account.tag
        while (last < re) {
            awaitNotPaused()
            val batch = try {
                w.copier.historyAfter(w.src, last.toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcError) {
                if (e.type.startsWith("TAKEOUT_INIT_DELAY")) {
                    problem("init-delay", "waiting for Telegram to approve the export session (${e.type})", SentryLevel.INFO)
                    report.phase("ממתין לאישור הייצוא בטלגרם")
                    log.warn("[$tag·${w.account.tag}] טלגרם מבקש לאשר את הייצוא — אשר בהודעת השירות")
                    delay(60_000)
                    continue
                }
                problem("history|${e.type}", "reading history failed: ${e.code} ${e.type}", extras = mapOf("after_id" to last.toString()))
                log.error("[$tag·${w.account.tag}] קריאת היסטוריה נכשלה: ${e.message}")
                delay(15_000)
                continue
            } catch (e: Exception) {
                problem("history|${e.javaClass.simpleName}", "reading history failed: ${e.message}", extras = mapOf("after_id" to last.toString()))
                log.error("[$tag·${w.account.tag}] קריאת היסטוריה נכשלה: ${e.message}")
                delay(15_000)
                continue
            }
            if (firstId == 0L && batch.isNotEmpty()) {
                firstId = TakeoutCopier.idOf(batch.first()).toLong()
                log.info("[$tag·$acc] הודעה ראשונה שהתקבלה: $firstId (פרוסה $rs–$re)")
                if (TakeoutDiagnostics.firstFar(firstId, rs, waveChunk)) {
                    anomaly("first-far|${rs / 100_000}", acc, rs, re, firstId, last, last, sent, mapOf("resumed" to waveResumed.toString()))
                }
            }
            val inRange = batch.filter { TakeoutCopier.idOf(it) <= re.toInt() }
            if (inRange.isEmpty()) {  // MTProto skips deleted ids natively; empty = range exhausted
                if (TakeoutDiagnostics.sliceSkipped(last, rs)) {
                    problem(
                        "slice-skipped|$acc|${rs / 100_000}", "worker got nothing from its slice", SentryLevel.INFO,
                        mapOf(
                            "account" to acc, "rs" to rs.toString(), "re" to re.toString(), "last" to last.toString(),
                            "batch_size" to batch.size.toString(),
                            "batch_first" to (batch.firstOrNull()?.let { TakeoutCopier.idOf(it) } ?: 0).toString(),
                            "batch_last" to (batch.lastOrNull()?.let { TakeoutCopier.idOf(it) } ?: 0).toString(),
                        ),
                    )
                }
                endedNormally = TakeoutDiagnostics.endedNormally(last, re, batch.isEmpty())
                break
            }
            for (m in inRange) {
                coroutineContext.ensureActive()
                awaitNotPaused()
                val id = TakeoutCopier.idOf(m)
                if (TakeoutDiagnostics.outsideSlice(id.toLong(), rs, re)) {
                    anomaly("outside-slice", acc, rs, re, firstId, last, last, sent, mapOf("id" to id.toString()))
                }
                var copied = 0
                if (m is MTPDmessage && filter.accepts(TakeoutCopier.kindOf(m), TakeoutCopier.fileNameOf(m))) {
                    if (job.skipArabic && containsArabic(m.vmessage)) {
                        log.info("[$tag·${w.account.tag}] דילוג על $id (ערבית)")
                    } else if (send(w, turns, m)) {
                        copied = 1
                    }
                } else if (m is MTPDmessage) {
                    log.info("[$tag·${w.account.tag}] דילוג על $id (לא תואם לסינון)")
                }
                last = id.toLong()
                sent++
                store.saveProgress(job.id) {
                    it.copy(workerLast = it.workerLast + (i to last), viaTakeout = true, copiedTotal = it.copiedTotal + copied)
                }
            }
        }
        return SliceResult(last, firstId, sent, endedNormally)
    }

    // ── Delivery ───────────────────────────────────────────────────────────────

    // ── Bots ─────────────────────────────────────────────────────────────────

    /**
     * The job's bots that can help: each must see the source and the target. A protected source cannot be copied by a
     * bot at all, so then none takes part. A bot that cannot help is left out; the job runs without it.
     */
    private suspend fun helpingBots(sourceProtected: Boolean): List<AccountClient> {
        val all = accounts.filter { it.account.isBot }
        if (all.isEmpty()) return all
        if (sourceProtected) {
            log.info("[$tag] המקור מוגן מהעברה — הבוטים לא משתתפים, הכל עובר בסשן הייצוא")
            return emptyList()
        }
        return all.filter { bot ->
            if (!bot.isReady) {
                report.phase("ממתין לחיבור הבוט ${bot.tag}")
                withTimeoutOrNull(BOT_READY_MS) { bot.awaitReady() }
            }
            if (!bot.isReady) {
                log.warn("[$tag] הבוט ${bot.tag} לא התחבר תוך דקה — ממשיך בלעדיו")
                return@filter false
            }
            val sees = botSees(bot, sourceChatId, job.source) && botSees(bot, targetChatId, job.target)
            if (!sees) log.warn("[$tag] הבוט ${bot.tag} לא רואה את המקור או היעד — ממשיך בלעדיו")
            sees
        }
    }

    /**
     * Whether [bot] can open the chat the regular account resolved to [chatId]: by that id first (the same chat, not
     * whatever the text resolves to for a bot), then by the job's text [raw] (a public @username the bot can look up
     * but has not seen by id yet).
     */
    private suspend fun botSees(bot: AccountClient, chatId: Long, raw: String): Boolean =
        bot.resolveChat(chatId.toString()).getOrNull()?.id == chatId || bot.resolveChat(raw).getOrNull()?.id == chatId

    private fun newTurns() = TakeoutTurns(bots.size, job.messagesPerTurn)

    /** Sends [m] by whoever's turn it is (see [TakeoutTurns]); what a bot cannot send goes through [w]'s export session. */
    private suspend fun send(w: Worker, turns: TakeoutTurns, m: MTPDmessage): Boolean {
        val who = turns.next(isBlocked(m.vrestriction_reason))
        if (who == 0) return deliver(w, m)
        return when (val r = botDeliver(bots[who - 1], m.vid)) {
            is BotResult.Sent -> r.copied
            is BotResult.HandBack -> deliver(w, m)
            is BotResult.Rest -> {
                turns.rest(who, r.untilMs)
                deliver(w, m)
            }
        }
    }

    private sealed interface BotResult {
        /** Done with the message: [copied] is false when it was skipped (empty after cleaning). */
        data class Sent(val copied: Boolean) : BotResult
        /** The bot cannot send it: the export session sends it. */
        data class HandBack(val why: String) : BotResult
        /** The bot must wait until [untilMs] (a long FloodWait): the export session sends this message. */
        data class Rest(val untilMs: Long) : BotResult
    }

    /** Copies message [id] of the source with [bot] over TDLib. */
    private suspend fun botDeliver(bot: AccountClient, id: Int): BotResult {
        val who = "$tag·${bot.tag}"
        val msg = bot.client.getMessage(sourceChatId, id.toLong() shl 20).getOrNull() ?: run {
            log.info("[$who] הבוט לא קיבל את הודעה $id — עוברת לחשבון עם סשן הייצוא")
            return BotResult.HandBack("not loaded")
        }
        if (msg.restrictionInfo != null) {
            log.info("[$who] הודעה $id חסומה בטלגרם — עוברת לחשבון עם סשן הייצוא")
            return BotResult.HandBack("restricted")
        }
        val content = Copier.copyContent(msg, job.stripLinks) ?: run {
            log.info("[$who] דילוג על $id (ריק אחרי ניקוי קישורים)")
            return BotResult.Sent(copied = false)
        }
        var retried = false
        while (true) {
            awaitNotPaused()
            limiters.getValue(bot.account.id).acquire { ms ->
                report.phase("תקרת ${senderLimit(job.perMinuteLimit, true)} הודעות לדקה לבוט — ממתין ${ms / 1000} שנ'")
            }
            report.phase("מעתיק הודעה $id")
            when (val r = bot.sendAndWait(targetChatId, content, BOT_STUCK_MS)) {
                is SendOutcome.Sent -> {
                    report.copied()
                    report.delivered(targetChatId, r.messageId.serverId())
                    log.success("[$who] הועתקה הודעה $id")
                    delay(Random.nextLong(1_400, 3_800))
                    return BotResult.Sent(copied = true)
                }
                is SendOutcome.Failed -> {
                    if (r.code == AccountClient.SEND_STUCK) {
                        log.warn("[$who] שליחת הודעה $id נתקעה — הבוט נח, ההודעה עוברת לחשבון עם סשן הייצוא")
                        return BotResult.Rest(System.currentTimeMillis() + BOT_STUCK_MS)
                    }
                    if (r.retryAfterSec in 1..60 && !retried) {
                        retried = true
                        log.warn("[$who] FloodWait ${r.retryAfterSec} שנ' — ממתין ומנסה שוב את הודעה $id")
                        report.phase("FloodWait — ממתין ${r.retryAfterSec} שנ'")
                        delay((r.retryAfterSec + 1) * 1000L)
                        continue
                    }
                    if (r.retryAfterSec > 0) {
                        log.warn("[$who] FloodWait ${r.retryAfterSec} שנ' — הבוט נח, הודעה $id עוברת לחשבון עם סשן הייצוא")
                        return BotResult.Rest(System.currentTimeMillis() + r.retryAfterSec * 1000L)
                    }
                    // A bot that may not post in the target stops the run (it is not handed back message after message).
                    if (isNoWriteRight(r.message)) throw SenderCannotPost(bot.tag, isBot = true)
                    log.warn("[$who] שליחת הודעה $id נכשלה (${r.code} ${r.message}) — עוברת לחשבון עם סשן הייצוא")
                    return BotResult.HandBack(r.message)
                }
            }
        }
    }

    // ── Delivery ───────────────────────────────────────────────────────────────

    /** Returns true when the message was copied to the target. */
    private suspend fun deliver(w: Worker, m: MTPDmessage): Boolean {
        val who = if (regular.size > 1 || bots.isNotEmpty()) "$tag·${w.account.tag}" else tag
        var attempts = 0
        while (true) {
            awaitNotPaused()
            limiters.getValue(w.account.account.id).acquire { ms ->
                report.phase("תקרת ${job.perMinuteLimit} הודעות לדקה — ממתין ${ms / 1000} שנ'")
            }
            report.phase("מעתיק הודעה ${m.vid}")
            try {
                return when (val r = w.copier.send(w.src, w.dst, m, job.stripLinks)) {
                    is TakeoutCopier.Sent.Ok -> {
                        report.copied()
                        if (r.messageId > 0) report.delivered(targetChatId, r.messageId.toLong())
                        log.success("[$who] הועתקה הודעה ${m.vid} (בלי הורדה)")
                        delay(Random.nextLong(1_400, 3_800))
                        true
                    }
                    is TakeoutCopier.Sent.Skipped -> {
                        log.info("[$who] דילוג על ${m.vid} (${r.why})")
                        false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TakeoutCopier.ForwardsRestricted) {
                log.warn("[$who] טלגרם חוסם שליחה בלי הורדה של הודעה ${m.vid} (${e.reason}) — מוריד ומעלה מחדש")
                reportReupload(w, m, e.reason, e.details, e.cause?.message ?: "")
                return reupload(w.account, m.vid)
            } catch (e: RpcError) {
                // Not counted as failed and its position is kept: the run stops, a manual start resumes from it.
                if (isNoWriteRight(e.type)) throw SenderCannotPost(w.account.tag, w.account.account.isBot)
                if (e.type != "CHAT_FORWARDS_RESTRICTED") {
                    if (fail(m, who, "${e.code} ${e.type}", ++attempts)) return false
                    continue
                }
                log.warn("[$who] טלגרם חוסם שליחה בלי הורדה של הודעה ${m.vid} — מוריד ומעלה מחדש")
                reportReupload(w, m, "restricted-without-check", emptyMap(), "${e.code} ${e.type}")
                return reupload(w.account, m.vid)
            } catch (e: Exception) {
                // A failed read of the source (TakeoutCopier.SourceReadFailed) is not a refusal by the target.
                if (e !is TakeoutCopier.SourceReadFailed && isNoWriteRight(e.message ?: "")) {
                    throw SenderCannotPost(w.account.tag, w.account.account.isBot)
                }
                if (fail(m, who, e.message ?: e.javaClass.simpleName, ++attempts)) return false
            }
        }
    }

    /** Reports a takeout problem to Sentry once per app version, job and [key]. */
    private fun problem(key: String, text: String, level: SentryLevel = SentryLevel.WARNING, extras: Map<String, String> = emptyMap()) {
        SentryOnce.message("takeout|${job.id}|$key", "Takeout: $text", level) { s ->
            s.setTag("job", tag)
            s.setTag("takeout", key.substringBefore('|'))
            extras.forEach { (k, v) -> s.setExtra(k, v) }
        }
    }

    /** [type] may carry a key suffix after '|' (e.g. a bucket); the reported type is the part before it. */
    private fun anomaly(
        typeKey: String, account: String, rs: Long, re: Long, firstId: Long, lastId: Long, workerLast: Long, sent: Int,
        more: Map<String, String> = emptyMap(),
    ) {
        val type = typeKey.substringBefore('|')
        problem(
            "order-anomaly|$typeKey", "order anomaly: $type", SentryLevel.WARNING,
            mapOf(
                "type" to type, "account" to account, "rs" to rs.toString(), "re" to re.toString(),
                "first_id" to firstId.toString(), "last_id" to lastId.toString(),
                "worker_last" to workerLast.toString(), "processed_count" to sent.toString(),
            ) + more,
        )
    }

    private fun reportStale(reason: String, p: Progress) {
        problem(
            "stale-progress|$reason|${p.lastId}", "saved progress on start ($reason)",
            if (reason == "resume") SentryLevel.INFO else SentryLevel.WARNING,
            mapOf(
                "last_id" to p.lastId.toString(), "wave_start" to p.waveStart.toString(), "wave_end" to p.waveEnd.toString(),
                "worker_last" to p.workerLast.toString(), "via_takeout" to p.viaTakeout.toString(), "mode" to job.mode.name,
                "saved_source_id" to p.sourceId.toString(), "source_id" to sourceChatId.toString(), "reason" to reason,
            ),
        )
    }

    /** One INFO event per run, sent when the first wave is opened or resumed. The key carries the wave start and last id, so a restart on the same position is not re-sent. */
    private fun reportFastStart(
        workers: List<Worker>, wave: Progress, slices: List<TakeoutDiagnostics.Slice>, latest: Long, latestError: String, resumed: Boolean,
    ) {
        problem(
            "fast-start|${wave.waveStart}|${wave.lastId}", "FAST multi-account run started", SentryLevel.INFO,
            mapOf(
                "accounts" to workers.joinToString(",") { it.account.tag },
                "first_wave" to "${wave.waveStart}-${wave.waveEnd}",
                "resumed" to resumed.toString(),
                "slices" to slices.joinToString(",") { "${workers[it.index % workers.size].account.tag}:${it.start}-${it.end}" },
                "latest" to latest.toString(),
                "latest_error" to latestError,
                "last_id" to wave.lastId.toString(), "wave_start" to wave.waveStart.toString(), "wave_end" to wave.waveEnd.toString(),
                "worker_last" to wave.workerLast.toString(), "via_takeout" to wave.viaTakeout.toString(), "mode" to job.mode.name,
            ),
        )
    }

    /** A fallback to download+upload goes to Sentry once per job, reason and media kind. */
    private fun reportReupload(w: Worker, m: MTPDmessage, reason: String, details: Map<String, String>, error: String) {
        val kind = TakeoutCopier.kindOf(m).name
        SentryOnce.message("takeout-reupload|${job.id}|$reason|$kind", "Takeout copy fell back to download+upload: $reason ($kind)", SentryLevel.WARNING) { s ->
            s.setFingerprint(listOf("takeout-reupload", reason, kind))
            s.setTag("job", tag)
            s.setTag("reason", reason)
            s.setTag("kind", kind)
            s.setTag("source_protected", w.src.isNoForwards.toString())
            s.setTag("account_id", w.account.account.id)
            s.setExtra("message_id", m.vid.toString())
            s.setExtra("source", "${w.src.title} (${w.src.bareId})")
            s.setExtra("link", "https://t.me/c/${w.src.bareId}/${m.vid}")
            s.setExtra("target", "${w.dst.title} (${w.dst.bareId})")
            s.setExtra("error", error)
            details.forEach { (k, v) -> s.setExtra(k, v) }
        }
    }

    /** Logs a failed send; returns true when the message is given up on. */
    private suspend fun fail(m: MTPDmessage, who: String, text: String, attempts: Int): Boolean {
        log.error("[$who] שליחת הודעה ${m.vid} נכשלה: $text")
        if (attempts >= 3) {
            problem("send-failed|$text", "send failed: $text", extras = mapOf("message_id" to m.vid.toString(), "kind" to TakeoutCopier.kindOf(m).name))
            report.failed()
            return true
        }
        delay(3_000L * attempts)
        return false
    }

    /** Downloads message [id] of the source with TDLib and uploads it to [targetChatId]; true when it was uploaded. */
    private suspend fun reupload(account: AccountClient, id: Int): Boolean {
        val msg = account.client.getMessage(sourceChatId, id.toLong() shl 20).getOrNull()
        val file = msg?.content?.mainFile()
        if (msg == null || file == null) {
            problem(
                if (msg == null) "reupload-not-in-tdlib" else "reupload-no-file",
                if (msg == null) "message not loaded in TDLib, cannot download it" else "TDLib message has no file to download",
                SentryLevel.ERROR,
                mapOf("message_id" to id.toString(), "content" to (msg?.content?.javaClass?.simpleName ?: "null")),
            )
            log.error("[$tag] הודעה $id לא נטענה ב-TDLib — לא ניתן להוריד אותה")
            report.failed()
            return false
        }
        var fileId = 0
        var copy: File? = null
        // A caption over the sender's limit: the media goes with its head, the rest follows as text right after it.
        var captionHead: FormattedText? = null
        var captionRest: FormattedText? = null
        try {
            var attempts = 0
            while (true) {
                awaitNotPaused()
                report.phase("מוריד הודעה $id")
                var downloadError = ""
                val path = account.download(file).getOrElse { e ->
                    downloadError = e.message ?: e.javaClass.simpleName
                    log.error("[$tag] הורדת הודעה $id נכשלה: ${e.message}")
                    null
                }
                if (path == null) {
                    if (++attempts >= 3) {
                        problem("download-failed|$downloadError", "download for re-upload failed: $downloadError", SentryLevel.ERROR,
                            mapOf("message_id" to id.toString(), "size" to file.size.toString()))
                        report.failed()
                        return false
                    }
                    delay(5_000)
                    continue
                }
                fileId = file.id
                // Upload from a fresh copy: given TDLib's cached path, TDLib would reuse the protected remote file.
                val c = copy ?: withContext(Dispatchers.IO) {
                    val src = File(path)
                    val dir = File(account.baseDir, "upload/$id").apply { mkdirs() }
                    File(dir, src.name).also { src.copyTo(it, overwrite = true) }
                }.also { copy = it }
                val content = Copier.uploadContent(msg, c.absolutePath, job.stripLinks, captionHead) ?: run {
                    problem("reupload-unsupported|${msg.content.javaClass.simpleName}", "re-upload skipped, content type not supported",
                        SentryLevel.INFO, mapOf("message_id" to id.toString()))
                    log.info("[$tag] דילוג על $id (סוג שלא ניתן להעלות)")
                    return false
                }
                report.phase("מעלה הודעה $id")
                when (val r = account.sendAndWait(targetChatId, content)) {
                    is SendOutcome.Sent -> {
                        report.copied()
                        report.delivered(targetChatId, r.messageId.serverId())
                        log.success("[$tag] הועתקה הודעה $id (הורדה והעלאה)")
                        captionRest?.let { rest ->
                            val ok = sendCaptionRest(account, targetChatId, rest) { log.warn("[$tag] שליחת המשך הכיתוב של $id נכשלה: $it") }
                            if (!ok) log.error("[$tag] המשך הכיתוב של הודעה $id לא נשלח")
                        }
                        return true
                    }
                    is SendOutcome.Failed -> {
                        if (r.retryAfterSec > 0) {
                            report.phase("FloodWait — ממתין ${r.retryAfterSec} שנ'")
                            delay((r.retryAfterSec + 1) * 1000L)
                            continue
                        }
                        if (isNoWriteRight(r.message)) throw SenderCannotPost(account.tag, account.account.isBot)
                        if (isCaptionTooLong(r.message) && captionHead == null) {
                            msg.content.caption()?.let { cleanText(it, job.stripLinks) }?.let { full ->
                                val (head, rest) = splitFormatted(full, 1024)
                                captionHead = head
                                captionRest = rest
                                log.warn("[$tag] הכיתוב של הודעה $id ארוך מדי — שולח עם תחילת הכיתוב, והמשך כהודעת טקסט אחריה")
                                continue
                            }
                        }
                        log.error("[$tag] העלאת הודעה $id נכשלה: ${r.code} ${r.message}")
                        if (++attempts >= 3) {
                            problem("upload-failed|${r.code}|${r.message}", "re-upload failed: ${r.code} ${r.message}", SentryLevel.ERROR,
                                mapOf("message_id" to id.toString()))
                            report.failed()
                            return false
                        }
                        delay(3_000L * attempts)
                    }
                }
            }
        } finally {
            if (fileId != 0) runCatching { account.deleteLocal(fileId) }
            copy?.parentFile?.deleteRecursively()
        }
    }

    /** A safe point: with a refresh wanted, leaves the run ([RefreshPoint]) when no account has a send in flight. */
    private fun safePoint() {
        if (!refreshWanted()) return
        val all = regular + bots
        // Kept for the give-up line: what blocked this safe point (null when it leaves).
        memory.noteSafePoint(safePointBlock(false, all.mapNotNull { it.notQuietReason() }, 0))
        if (exitForRefresh(true, all.all { it.isQuiet() }, true)) {
            log.info("[$tag] 🔄 נקודה בטוחה — עוצר זמנית התחלת פעולות חדשות")
            throw RefreshPoint()
        }
    }

    private suspend fun awaitNotPaused() {
        if (paused.value) {
            report.phase("מושהה")
            paused.first { !it }
        }
    }

    /** TDLib chat id → bare MTProto id (-100xxxx → xxxx, -xxxx → xxxx). */
    private fun bare(chatId: Long): Long = if (chatId <= -CHANNEL_SHIFT) -chatId - CHANNEL_SHIFT else -chatId

    private companion object {
        const val CHANNEL_SHIFT = 1_000_000_000_000L
        /** How long a bot that is not connected yet is waited for before the job starts without it. */
        const val BOT_READY_MS = 60_000L
        /** A bot's server-side copy still pending after this is cancelled and the message goes through the export session. */
        const val BOT_STUCK_MS = 90_000L
    }
}
