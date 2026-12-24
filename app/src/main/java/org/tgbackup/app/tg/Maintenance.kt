package org.tgbackup.app.tg

import java.io.File

/** Pure file-level helpers for resetting the message database (db.sqlite). No TDLib here. */
object DbReset {
    /**
     * One account's message db is reset at most once in this long (24 hours). Each account counts on its own; resets
     * never overlap anyway, as refreshes run one by one under AccountManager's mutex.
     */
    const val ACCOUNT_GAP_MS = 86_400_000L
    const val BACKUP_KEEP_MS = 86_400_000L

    /** An account whose reset was rolled back is not reset again for this long (7 days). */
    const val ROLLED_BACK_GAP_MS = 604_800_000L

    private const val PREFIX = "db-reset-"
    private const val LAST_FILE = "db-reset-last.txt"
    private const val ROLLED_BACK_FILE = "db-reset-rolled-back.txt"
    internal val FILES = listOf("db.sqlite", "db.sqlite-wal", "db.sqlite-shm")

    /**
     * A user account whose message db alone reached [limitBytes] (Settings → מטמון, [CacheLimit.bytes]). [lastResetAt] is
     * this account's own last reset ([readLast]).
     */
    fun shouldReset(isBot: Boolean, dbBytes: Long, limitBytes: Long, lastResetAt: Long, now: Long, rolledBackAt: Long): Boolean =
        !isBot && dbBytes >= limitBytes && now - lastResetAt >= ACCOUNT_GAP_MS &&
            (rolledBackAt == 0L || now - rolledBackAt >= ROLLED_BACK_GAP_MS)

    /**
     * When this account's message db was last reset: its stamp (accountDir/db-reset-last.txt), or the newest
     * db-reset-<ms> backup folder when that is newer (a failed stamp write, or a reset made before 0.3.8, when the stamp
     * was one for the whole app); 0 when never.
     */
    fun readLast(accountDir: File): Long {
        val newestBackup = accountDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(PREFIX) }
            ?.mapNotNull { it.name.removePrefix(PREFIX).toLongOrNull() }
            ?.maxOrNull() ?: 0L
        return maxOf(readStamp(File(accountDir, LAST_FILE)), newestBackup)
    }

    fun writeLast(accountDir: File, at: Long) = writeStamp(File(accountDir, LAST_FILE), at)

    /** When this account's reset was last rolled back (accountDir/db-reset-rolled-back.txt), 0 when never. */
    fun readRolledBack(accountDir: File): Long = readStamp(File(accountDir, ROLLED_BACK_FILE))

    fun writeRolledBack(accountDir: File, at: Long) = writeStamp(File(accountDir, ROLLED_BACK_FILE), at)

    private fun readStamp(f: File): Long =
        try {
            f.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        }

    private fun writeStamp(f: File, at: Long) {
        f.parentFile?.mkdirs()
        f.writeText(at.toString())
    }

    private val defaultRename: (File, File) -> Boolean = { a, b -> a.renameTo(b) }
    private val defaultDelete: (File) -> Boolean = { it.delete() }
    private val defaultPause: () -> Unit = { Thread.sleep(500) }

    /** One rename, tried a second time after [pause] (Windows may hold a file for a moment); an exception counts as false. */
    private fun renameTwice(a: File, b: File, rename: (File, File) -> Boolean, pause: () -> Unit): Boolean {
        if (runCatching { rename(a, b) }.getOrDefault(false)) return true
        pause()
        return runCatching { rename(a, b) }.getOrDefault(false)
    }

    /**
     * Deletes db.sqlite(+wal/shm) from [db], so TDLib starts an empty message database (td.binlog stays). True when
     * none of them is left.
     */
    private fun wipeSqlite(db: File, delete: (File) -> Boolean): Boolean {
        // Each one is tried, also after a failure.
        for (n in FILES) {
            val f = File(db, n)
            if (f.exists()) runCatching { delete(f) }
        }
        return FILES.none { File(db, it).exists() }
    }

    private fun present(dir: File): String = FILES.filter { File(dir, it).exists() }.joinToString().ifEmpty { "כלום" }

    /**
     * Moves db.sqlite(+wal/shm) into accountDir/db-reset-<now>/. Each rename is tried twice. On a failure the files
     * already moved are put back and null is returned. If putting them back fails too, the reset is completed instead
     * (the rest is moved, whatever still stays in db/ is deleted, so no -wal/-shm is left without its db.sqlite), the
     * backup folder is returned and [note] tells the real state.
     */
    fun backup(
        accountDir: File,
        now: Long,
        rename: (File, File) -> Boolean = defaultRename,
        delete: (File) -> Boolean = defaultDelete,
        pause: () -> Unit = defaultPause,
        note: (String) -> Unit = {},
    ): File? {
        val db = File(accountDir, "db")
        if (!File(db, "db.sqlite").isFile) return null
        val dir = File(accountDir, PREFIX + now)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val moved = mutableListOf<String>()
        var failed: String? = null
        for (n in FILES) {
            val src = File(db, n)
            if (!src.exists()) continue
            if (renameTwice(src, File(dir, n), rename, pause)) moved += n else { failed = n; break }
        }
        if (failed == null) return dir
        var back = true
        for (n in moved.reversed()) {
            if (!renameTwice(File(dir, n), File(db, n), rename, pause)) { back = false; break }
        }
        if (back) {
            dir.delete()
            return null
        }
        // Half moved and cannot be put back: finish the reset rather than leave a broken database.
        for (n in FILES) {
            val src = File(db, n)
            if (src.exists()) renameTwice(src, File(dir, n), rename, pause)
        }
        val empty = wipeSqlite(db, delete)
        note(
            "העברת $failed לגיבוי נכשלה וגם החזרת הקבצים נכשלה — האיפוס הושלם: בגיבוי ${present(dir)}; " +
                if (empty) "המסד ב-db ריק" else "ב-db נשארו ${present(db)} (המחיקה נכשלה)",
        )
        return dir
    }

    /**
     * Puts backed-up files back into accountDir/db/, replacing whatever is there; stops at the first failed delete or
     * rename (each rename is tried twice). On any failure (also a backup without db.sqlite) the sqlite files in db/
     * are deleted, so TDLib starts an empty database (td.binlog is whole) and no -wal/-shm stays without its
     * db.sqlite; [note] tells the real state. The backup folder is deleted only on success.
     */
    fun restore(
        accountDir: File,
        backupDir: File,
        rename: (File, File) -> Boolean = defaultRename,
        delete: (File) -> Boolean = defaultDelete,
        pause: () -> Unit = defaultPause,
        note: (String) -> Unit = {},
    ): Boolean {
        val db = File(accountDir, "db").apply { mkdirs() }
        val problem: String? = run {
            if (!File(backupDir, "db.sqlite").isFile) return@run "בגיבוי אין db.sqlite"
            // What the fresh instance made goes first (also a -wal the backup did not have).
            for (n in FILES) {
                val dst = File(db, n)
                if (dst.exists() && !runCatching { delete(dst) }.getOrDefault(false)) return@run "מחיקת $n החדש נכשלה"
            }
            for (n in FILES) {
                val src = File(backupDir, n)
                if (src.exists() && !renameTwice(src, File(db, n), rename, pause)) return@run "החזרת $n נכשלה"
            }
            null
        }
        if (problem == null) {
            backupDir.delete()
            return true
        }
        val empty = wipeSqlite(db, delete)
        note(
            "$problem — " + (if (empty) "המסד נמחק, TDLib יתחיל ממסד ריק" else "ב-db נשארו ${present(db)} (המחיקה נכשלה)") +
                "; בגיבוי נשארו ${present(backupDir)}",
        )
        return false
    }

    /** Deletes the contents of accountDir/files/, keeping the folder itself. */
    fun emptyFiles(accountDir: File) {
        File(accountDir, "files").listFiles()?.forEach { it.deleteRecursively() }
    }

    fun purgeOldBackups(accountDir: File, now: Long): Int {
        var n = 0
        accountDir.listFiles()?.forEach { f ->
            if (!f.isDirectory || !f.name.startsWith(PREFIX)) return@forEach
            val ts = f.name.removePrefix(PREFIX).toLongOrNull() ?: return@forEach
            if (now - ts > BACKUP_KEEP_MS && f.deleteRecursively()) n++
        }
        return n
    }
}

object StorageClean {
    const val TTL_S = 86_400
    const val IMMUNITY_S = 7_200
    const val GAP_MS = 86_400_000L
}

object IdleRefresh {
    const val AGE_MS = 86_400_000L
    const val TICK_MS = 600_000L
    const val FIRST_MS = 3_600_000L

    const val AGE_REASON = "חשבון פנוי 24 שעות"
    const val CACHE_REASON = "מסד ההודעות עבר את מגבלת המטמון (חשבון פנוי)"

    /**
     * Why an idle account (no running job uses it, no open send) is refreshed now, or null: its message db is over the
     * cache limit and may be reset ([dbResetDue], with the reset's own rule: a user account, at most once a day, not
     * after a roll-back), so it does not wait for its instance to be a day old (every restart and update starts that
     * day again); or its instance is [AGE_MS] old.
     */
    fun reason(dbResetDue: Boolean, instanceAgeMs: Long): String? = when {
        dbResetDue -> CACHE_REASON
        instanceAgeMs >= AGE_MS -> AGE_REASON
        else -> null
    }
}
