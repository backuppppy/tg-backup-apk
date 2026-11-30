package org.tgbackup.app.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tgbackup.app.BuildConfig
import org.tgbackup.app.engine.LogBus
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** The app's newest official release (GitHub's "latest" never returns a Pre-release; 404 while there is none). */
const val APP_LATEST_RELEASE_URL = "https://api.github.com/repos/backuppppy/tg-backup-apk/releases/latest"

/** How often a running app looks for a new official release (and once at start). */
const val APP_UPDATE_CHECK_EVERY_MS = 24 * 3_600_000L

/** How long "אחר כך" hides the banner for the same release. */
const val APP_UPDATE_SNOOZE_MS = 24 * 3_600_000L

/** A read that gets no bytes for this long gives the download up. */
private const val DOWNLOAD_STALL_MS = 60_000

private const val MSG_DOWNLOAD_FAILED = "הורדת העדכון נכשלה. אפשר לנסות שוב."
private const val MSG_BAD_FILE = "הקובץ שהורד פגום. אפשר לנסות שוב."
private const val MSG_STALLED = "ההורדה נתקעה. אפשר לנסות שוב."
private const val MSG_NOT_OPENED = "ההתקנה לא נפתחה. אפשר לנסות שוב."

/** Shown when Android first needs the user to allow installs from this app. */
const val MSG_ALLOW_INSTALLS = "צריך לאשר התקנה מהאפליקציה, ואז ללחוץ שוב על עדכן"

/** What the update banner shows: [phase] is available / downloading / ready / error. */
data class AppUpdateState(
    val release: AppRelease,
    val phase: String = "available",
    val progress: Int = 0,
    val error: String? = null,
)

private class UpdateFailed(message: String) : Exception(message)

/**
 * The update from inside the app, official releases only. [start] checks [APP_LATEST_RELEASE_URL] now and every 24 h
 * while the process lives; a failed check (offline, a GitHub error, 404 while there is no official release) changes
 * nothing and is never reported. [state] is null when there is nothing newer or the user put that release off
 * ([snooze], saved for 24 h). [downloadAndInstall] fetches the APK into `cacheDir/updates/`, checks its size and
 * SHA-256 and opens Android's installer.
 */
class AppUpdater(
    private val context: Context,
    private val log: LogBus,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val offer = MutableStateFlow<AppUpdateState?>(null)
    private val shown = MutableStateFlow<AppUpdateState?>(null)
    val state: StateFlow<AppUpdateState?> = shown.asStateFlow()

    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val dir = File(context.cacheDir, "updates")
    private val downloading = Mutex()
    private val installing = AtomicBoolean(false)
    private var wakeUp: Job? = null

    /** Checks now and then every 24 h. An APK left from an earlier update goes first. */
    fun start() {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { dir.listFiles()?.forEach { it.delete() } } }
            while (true) {
                checkNow()
                delay(APP_UPDATE_CHECK_EVERY_MS)
            }
        }
    }

    /** One check: a release newer than this app is offered (a newer one replaces an older offer). */
    suspend fun checkNow() {
        val text = fetchLatest()
        if (text == null) {
            // One line per check (at start and daily), no Sentry: offline, a GitHub error and 404 look alike.
            log.info("בדיקת עדכון: אין גרסה רשמית או שהבדיקה נכשלה (אין רשת / שגיאה מ-GitHub / HTTP 404)")
            return
        }
        val wanted = parseAppLatest(text)?.takeIf { isNewerRelease(BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER, it) }
        setOffer { current ->
            when {
                // Never change the release under a running download.
                current?.phase == "downloading" -> current
                wanted == null -> null
                current?.release == wanted -> current
                else -> AppUpdateState(wanted)
            }
        }
    }

    /** "אחר כך": this release is not shown again for 24 h (a newer one is). */
    fun snooze() {
        val release = offer.value?.release ?: return
        prefs.edit()
            .putString("update_snooze_tag", tagOf(release))
            .putLong("update_snooze_until", now() + APP_UPDATE_SNOOZE_MS)
            .apply()
        publish()
    }

    /** Whether Android must first be told to allow installs from this app (API 26+). */
    fun needsInstallPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen that allows installs from this app. */
    fun openInstallPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
            )
        }
    }

    /**
     * "עדכן עכשיו": downloads the APK when needed (a checked file is reused) and opens Android's installer, from the
     * application context so a screen closed during the download does not matter. A second call while one runs does
     * nothing.
     */
    fun downloadAndInstall() {
        if (!installing.compareAndSet(false, true)) return
        scope.launch {
            try {
                val file = try {
                    download()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    return@launch
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) {
                    runCatching { context.startActivity(intent) }.onFailure {
                        log.warn("$MSG_NOT_OPENED (${it::class.java.simpleName}: ${it.message})")
                        fail(MSG_NOT_OPENED)
                    }
                }
            } finally {
                installing.set(false)
            }
        }
    }

    private suspend fun download(): File = downloading.withLock {
        val release = offer.value?.release ?: throw UpdateFailed(MSG_DOWNLOAD_FAILED)
        val target = File(dir, "tgbackup-${tagOf(release)}.apk")
        if (offer.value?.phase == "ready" && target.isFile && target.length() == release.size) return target
        setOffer { it?.copy(phase = "downloading", progress = 0, error = null) }
        val part = File(dir, "${target.name}.part")
        try {
            withContext(Dispatchers.IO) {
                dir.mkdirs()
                openDownload(release.apkUrl).use { copyChecked(it, release, part) }
                if (!part.renameTo(target)) throw IOException("rename failed")
            }
        } catch (e: Throwable) {
            part.delete()
            target.delete()
            if (e is CancellationException) throw e
            val message = when (e) {
                is UpdateFailed -> e.message ?: MSG_BAD_FILE
                is SocketTimeoutException -> MSG_STALLED
                else -> MSG_DOWNLOAD_FAILED
            }
            fail(message)
            log.warn("$message (${e::class.java.simpleName}: ${e.message})")
            throw e
        }
        setOffer { it?.copy(phase = "ready", progress = 100) }
        target
    }

    /** [input] into [part], with the progress; throws [UpdateFailed] unless its size and SHA-256 are the release's. */
    private fun copyChecked(input: InputStream, release: AppRelease, part: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        var read = 0L
        var lastPercent = 0
        part.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                read += n
                // More than GitHub said: not the file it described.
                if (read > release.size) throw UpdateFailed(MSG_BAD_FILE)
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
                val percent = if (release.size > 0) (read * 100 / release.size).toInt() else 0
                if (percent != lastPercent) {
                    lastPercent = percent
                    setOffer { it?.copy(progress = percent) }
                }
            }
        }
        if (read != release.size) throw UpdateFailed(MSG_BAD_FILE)
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (release.sha256 != null && hex != release.sha256) throw UpdateFailed(MSG_BAD_FILE)
    }

    private fun fail(message: String) = setOffer { it?.copy(phase = "error", progress = 0, error = message) }

    private fun setOffer(f: (AppUpdateState?) -> AppUpdateState?) {
        synchronized(this) { offer.value = f(offer.value) }
        publish()
    }

    /** The banner's value now; while the offer is put off, wakes itself when the 24 h end. */
    private fun publish(): Unit = synchronized(this) {
        val o = offer.value
        // A download the user started is never hidden.
        val hiddenFor = o?.takeIf { it.phase != "downloading" && prefs.getString("update_snooze_tag", null) == tagOf(it.release) }
            ?.let { prefs.getLong("update_snooze_until", 0) - now() }?.takeIf { it > 0 }
        shown.value = if (hiddenFor != null) null else o
        wakeUp?.cancel()
        wakeUp = hiddenFor?.let { ms -> scope.launch { delay(ms); publish() } }
    }

    private fun tagOf(release: AppRelease) = "${release.version}-build.${release.build}"

    /** GitHub's `releases/latest` body, or null for anything but a 200 (404 while there is no official release). */
    private suspend fun fetchLatest(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(APP_LATEST_RELEASE_URL).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 20_000
                c.readTimeout = 30_000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "TGBackup")
                if (c.responseCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }

    /** The APK's bytes (GitHub redirects the asset URL to another host, which HttpURLConnection follows). */
    private fun openDownload(url: String): InputStream {
        var target = URL(url)
        repeat(5) {
            val c = target.openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = DOWNLOAD_STALL_MS
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "TGBackup")
            when (val code = c.responseCode) {
                200 -> return c.inputStream
                301, 302, 303, 307, 308 -> {
                    val next = c.getHeaderField("Location") ?: throw IOException("HTTP $code without Location")
                    c.disconnect()
                    target = URL(target, next)
                }
                else -> {
                    c.disconnect()
                    throw IOException("HTTP $code")
                }
            }
        }
        throw IOException("too many redirects")
    }
}
