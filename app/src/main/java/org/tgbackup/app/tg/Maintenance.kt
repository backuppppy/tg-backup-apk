package org.tgbackup.app.tg

import java.io.File

/** Pure file-level helpers for resetting the message database (db.sqlite). No TDLib here. */
object DbReset {
    const val THRESHOLD_BYTES = 1_073_741_824L
    const val MIN_GAP_MS = 28_800_000L
    const val BACKUP_KEEP_MS = 86_400_000L

    private const val PREFIX = "db-reset-"
    private val FILES = listOf("db.sqlite", "db.sqlite-wal", "db.sqlite-shm")

    fun shouldReset(isBot: Boolean, dbBytes: Long, lastResetAt: Long, now: Long): Boolean =
        !isBot && dbBytes >= THRESHOLD_BYTES && now - lastResetAt >= MIN_GAP_MS

    private fun lastFile(rootDir: File) = File(File(rootDir, "tdlib"), "db-reset-last.txt")

    fun readLast(rootDir: File): Long =
        try {
            lastFile(rootDir).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        }

    fun writeLast(rootDir: File, at: Long) {
        val f = lastFile(rootDir)
        f.parentFile?.mkdirs()
        f.writeText(at.toString())
    }

    /** Moves db.sqlite(+wal/shm) into accountDir/db-reset-<now>/. On any failure everything is put back and null returned. */
    fun backup(
        accountDir: File,
        now: Long,
        rename: (File, File) -> Boolean = { a, b -> a.renameTo(b) },
    ): File? {
        val db = File(accountDir, "db")
        if (!File(db, "db.sqlite").isFile) return null
        val dir = File(accountDir, PREFIX + now)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val moved = mutableListOf<String>()
        var ok = true
        try {
            for (n in FILES) {
                val src = File(db, n)
                if (!src.exists()) continue
                if (rename(src, File(dir, n))) moved += n else { ok = false; break }
            }
        } catch (_: Exception) {
            ok = false
        }
        if (ok) return dir
        for (n in moved.reversed()) {
            try { File(dir, n).renameTo(File(db, n)) } catch (_: Exception) {}
        }
        dir.delete()
        return null
    }

    /** Puts backed-up files back into accountDir/db/, replacing whatever is there. */
    fun restore(accountDir: File, backupDir: File): Boolean {
        val db = File(accountDir, "db").apply { mkdirs() }
        var ok = true
        for (n in FILES) {
            val src = File(backupDir, n)
            val dst = File(db, n)
            if (src.exists()) {
                if (dst.exists()) dst.delete()
                if (!src.renameTo(dst)) ok = false
            } else if (dst.exists()) {
                // the backup had no such file (e.g. no -wal); a stale fresh one must not stay
                dst.delete()
            }
        }
        if (ok) backupDir.delete()
        return ok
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
}
