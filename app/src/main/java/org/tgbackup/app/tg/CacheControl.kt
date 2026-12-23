package org.tgbackup.app.tg

import java.io.File

/**
 * The cache limit each account may keep (Settings → מטמון): its media (files/) and its message database (db.sqlite)
 * together. td.binlog (the login) is never counted and never touched.
 */
object CacheLimit {
    const val DEFAULT_MB = 1024L
    /** Below this a message db would be reset at every refresh. */
    const val MIN_MB = 256L
    const val MAX_MB = 1_048_576L
    const val MB = 1_048_576L

    fun clampMb(mb: Long): Long = mb.coerceIn(MIN_MB, MAX_MB)

    fun bytes(mb: Long): Long = clampMb(mb) * MB

    /** How much media may stay so that media and db together fit [limitBytes] (0 when the db alone fills it). */
    fun mediaTarget(limitBytes: Long, dbBytes: Long): Long = (limitBytes - dbBytes).coerceAtLeast(0)

    /** Whether the media must be cut down: together over the limit, and there is media above the target. */
    fun mediaOver(limitBytes: Long, mediaBytes: Long, dbBytes: Long): Boolean =
        mediaBytes + dbBytes > limitBytes && mediaBytes > mediaTarget(limitBytes, dbBytes)
}

/** One account's cache on disk. [backupBytes] are the db-reset-<ms> backups, deleted by themselves after 24 hours. */
data class AccountCache(
    val id: String,
    val tag: String,
    val isBot: Boolean,
    val mediaBytes: Long,
    val dbBytes: Long,
    val backupBytes: Long,
) {
    /** What this account takes on disk now (its login file aside). */
    val totalBytes: Long get() = mediaBytes + dbBytes + backupBytes
}

/** Sizes on disk of one account directory (tdlib/<id>). Never throws: what cannot be read counts 0. */
object CacheMeasure {
    fun media(accountDir: File): Long = sizeOf(File(accountDir, "files"))

    fun db(accountDir: File): Long = DbReset.FILES.sumOf { runCatching { File(accountDir, "db/$it").length() }.getOrDefault(0L) }

    fun backups(accountDir: File): Long =
        accountDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("db-reset-") }?.sumOf { sizeOf(it) } ?: 0L

    /** Everything under the app's data folder: every account, the logs, the settings, the exports' work files. */
    fun all(dataDir: File): Long = sizeOf(dataDir)

    private fun sizeOf(dir: File): Long =
        runCatching { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
}

/**
 * The Settings screen's lines: per account (largest first) and in total, all in bytes. [diskBytes] is the whole data
 * folder on disk now, measured, not a sum of limits.
 */
data class CacheReport(
    val limitMb: Long,
    val accounts: List<AccountCache>,
    val diskBytes: Long = 0,
) {
    val mediaBytes: Long get() = accounts.sumOf { it.mediaBytes }
    val dbBytes: Long get() = accounts.sumOf { it.dbBytes }
    val backupBytes: Long get() = accounts.sumOf { it.backupBytes }

    /** What the accounts take together now. */
    val accountsBytes: Long get() = accounts.sumOf { it.totalBytes }
}

/** "1.5GB" / "320MB" for the screens. */
fun formatBytes(bytes: Long): String {
    val mb = bytes.coerceAtLeast(0) / CacheLimit.MB.toDouble()
    return if (mb >= 1024) String.format(java.util.Locale.ROOT, "%.1fGB", mb / 1024) else "${mb.toLong()}MB"
}
