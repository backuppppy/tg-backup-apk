package org.tgbackup.app.memory

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import io.sentry.IScope
import io.sentry.SentryLevel
import kotlinx.coroutines.delay
import org.tgbackup.app.BuildConfig
import org.tgbackup.app.engine.JobManager
import org.tgbackup.app.engine.LogBus
import org.tgbackup.app.engine.SentryOnce
import org.tgbackup.app.tg.AccountManager
import java.io.File

/**
 * The app's memory, as on the desktop (0.3.4): on 17/12/2026 TDLib kept every message in memory until the program died.
 * Every minute a reading; every 30 minutes a log line; a step of the phone's RAM passed → a warning and Sentry
 * (memory-high); 20,000 and 200,000 copies → Sentry with the growth per message (memory-per-message), so a fix that
 * works shows as near 0 KB. Android ends the process on its own, so a crash is told by Android's exit reasons
 * ([reportPastExits]), not by a file left behind.
 */
class MemoryWatch(
    private val context: Context,
    private val log: LogBus,
    private val jobs: JobManager,
    private val accounts: AccountManager,
    private val dataDir: File,
) {
    private class Sample(val nativeHeap: Long, val javaUsed: Long, val javaMax: Long, val pss: Long?) {
        fun describe(): String {
            val mb = { b: Long -> "%,dMB".format(b / MB) }
            return "TDLib ושאר הקוד הנייטיב ${mb(nativeHeap)}, Java ${mb(javaUsed)}" + (pss?.let { ", סה\"כ ${mb(it)}" } ?: "")
        }
    }

    private val startedAt = System.currentTimeMillis()
    private val copied = CopiedCounter()
    private val totalRam: Long = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
    }.getOrDefault(0L)
    private val alarm = MemoryAlarm(totalRam)

    /** [withPss]: the whole process (Debug.getMemoryInfo takes some ms, so only for the log line and reports). */
    private fun sample(withPss: Boolean): Sample {
        val rt = Runtime.getRuntime()
        val pss = if (withPss) runCatching { Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss * 1024L }.getOrNull() else null
        return Sample(Debug.getNativeHeapAllocatedSize(), rt.totalMemory() - rt.freeMemory(), rt.maxMemory(), pss)
    }

    private fun tdlibDbBytes(): Long = runCatching {
        File(dataDir, "tdlib").listFiles().orEmpty().sumOf { acc ->
            File(acc, "db").listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
        }
    }.getOrDefault(0L)

    private fun extras(s: IScope, m: Sample) {
        s.setExtra("native_heap_mb", (m.nativeHeap / MB).toString())
        s.setExtra("java_used_mb", (m.javaUsed / MB).toString())
        s.setExtra("java_max_mb", (m.javaMax / MB).toString())
        m.pss?.let { s.setExtra("process_pss_mb", (it / MB).toString()) }
        s.setExtra("phone_ram_mb", (totalRam / MB).toString())
        s.setExtra("copied_since_start", copied.sinceStart.toString())
        s.setExtra("tdlib_db_mb", (tdlibDbBytes() / MB).toString())
        s.setExtra("accounts", accounts.clients.value.size.toString())
        s.setExtra("running_jobs", jobs.statuses.value.values.count { it.running }.toString())
        s.setExtra("uptime_hours", ((System.currentTimeMillis() - startedAt) / 3_600_000).toString())
    }

    suspend fun run() {
        val first = sample(withPss = false)
        copied.update(jobs.statuses.value.mapValues { it.value.copiedTotal })
        var minute = 0
        val milestones = mutableListOf(20_000L, 200_000L)
        while (true) {
            delay(60_000)
            minute++
            val n = copied.update(jobs.statuses.value.mapValues { it.value.copiedTotal })
            val logNow = minute % 30 == 0
            val m = runCatching { sample(withPss = logNow) }.getOrNull() ?: continue
            // The native heap is where TDLib keeps messages: its growth per copy is the number that shows the leak.
            val growth = m.nativeHeap - first.nativeHeap
            val perMsg = kbPerMessage(growth, n)
            val line = "זיכרון: ${m.describe()} | הועתקו מאז ההפעלה ${"%,d".format(n)}" +
                (perMsg?.let { " | גידול ~$it KB להודעה" } ?: "")
            if (logNow) {
                log.info("$line | מסדי TDLib ${"%,d".format(tdlibDbBytes() / MB)}MB")
                accounts.usageLine().takeIf { it.isNotEmpty() }?.let { log.info(it) }
            }
            alarm.check(m.nativeHeap)?.let { pct ->
                log.warn("הזיכרון של TDLib עבר $pct% מה-RAM של הטלפון — $line")
                SentryOnce.message("memory-high|${BuildConfig.VERSION_NAME}|$pct", "TDLib memory passed $pct% of the phone's RAM", SentryLevel.WARNING) { s ->
                    extras(s, m)
                    perMsg?.let { s.setExtra("kb_per_copied_message", it.toString()) }
                }
            }
            if (milestones.isNotEmpty() && n >= milestones[0]) {
                val at = milestones.removeAt(0)
                SentryOnce.message("memory-per-message|${BuildConfig.VERSION_NAME}|$at", "Memory after $at copies: ${perMsg ?: "?"} KB per message", SentryLevel.INFO) { s ->
                    extras(s, m)
                    s.setExtra("growth_mb", (growth / MB).toString())
                    perMsg?.let { s.setExtra("kb_per_copied_message", it.toString()) }
                }
            }
        }
    }

    /**
     * Why earlier runs ended, from Android (API 30+): low memory, a crash, a native crash, an ANR. Each one once (the time
     * of the newest one reported is kept in a file), to the log and Sentry, with its memory at the end.
     */
    fun reportPastExits() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val mark = File(dataDir, "last-exit-reported.txt")
        val after = runCatching { mark.readText().trim().toLong() }.getOrDefault(0L)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exits = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 10) }.getOrNull() ?: return
        val fresh = exits.filter { it.timestamp > after }
        if (fresh.isEmpty()) return
        runCatching { mark.writeText(fresh.maxOf { it.timestamp }.toString()) }
        // On the very first run there is no mark: only what happened in the last day counts.
        val since = if (after == 0L) System.currentTimeMillis() - 86_400_000L else 0L
        for (e in fresh.filter { it.timestamp > since }) {
            val name = exitReasonName(e.reason) ?: continue
            val pssMb = e.pss / 1024
            val rssMb = e.rss / 1024
            val at = java.time.Instant.ofEpochMilli(e.timestamp)
            log.warn("ההפעלה הקודמת של האפליקציה הסתיימה: $name ($at, זיכרון ${pssMb}MB)")
            SentryOnce.message("app-exit|${BuildConfig.VERSION_NAME}|$name", "The app ended: $name", SentryLevel.WARNING) { s ->
                s.setExtra("time", at.toString())
                s.setExtra("pss_mb", pssMb.toString())
                s.setExtra("rss_mb", rssMb.toString())
                s.setExtra("description", e.description.orEmpty().take(200))
                s.setExtra("phone_ram_mb", (totalRam / MB).toString())
            }
        }
    }

    private companion object {
        const val MB = 1024L * 1024
    }
}
