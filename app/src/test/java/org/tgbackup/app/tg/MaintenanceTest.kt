package org.tgbackup.app.tg

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaintenanceTest {
    private fun tmp(): File = Files.createTempDirectory("maint").toFile()

    private fun account(): File {
        val a = File(tmp(), "tdlib/1").apply { mkdirs() }
        val db = File(a, "db").apply { mkdirs() }
        File(db, "td.binlog").writeText("bin")
        File(db, "db.sqlite").writeText("main")
        File(db, "db.sqlite-wal").writeText("wal")
        File(db, "db.sqlite-shm").writeText("shm")
        File(a, "files").apply { mkdirs() }
        return a
    }

    @Test
    fun noResetForBotOrSmallDb() {
        assertFalse(DbReset.shouldReset(true, DbReset.THRESHOLD_BYTES * 2, 0, 1_000_000_000_000))
        assertFalse(DbReset.shouldReset(false, DbReset.THRESHOLD_BYTES - 1, 0, 1_000_000_000_000))
    }

    @Test
    fun resetAtThreshold() {
        assertTrue(DbReset.shouldReset(false, DbReset.THRESHOLD_BYTES, 0, 1_000_000_000_000))
    }

    @Test
    fun oneResetPerEightHoursSurvivesRestart() {
        val root = tmp()
        assertEquals(0L, DbReset.readLast(root))
        DbReset.writeLast(root, 5_000_000L)
        assertEquals(5_000_000L, DbReset.readLast(root))
        val last = DbReset.readLast(root)
        assertFalse(DbReset.shouldReset(false, DbReset.THRESHOLD_BYTES, last, last + DbReset.MIN_GAP_MS - 1))
        assertTrue(DbReset.shouldReset(false, DbReset.THRESHOLD_BYTES, last, last + DbReset.MIN_GAP_MS))
    }

    @Test
    fun backupMovesOnlyTheSqliteFiles() {
        val a = account()
        val b = assertNotNull(DbReset.backup(a, 123L))
        assertEquals(File(a, "db-reset-123"), b)
        val db = File(a, "db")
        assertTrue(File(db, "td.binlog").exists())
        for (n in listOf("db.sqlite", "db.sqlite-wal", "db.sqlite-shm")) {
            assertFalse(File(db, n).exists())
            assertTrue(File(b, n).exists())
        }
    }

    @Test
    fun missingWalAndShmAreSkipped() {
        val a = account()
        File(a, "db/db.sqlite-wal").delete()
        File(a, "db/db.sqlite-shm").delete()
        val b = assertNotNull(DbReset.backup(a, 1L))
        assertTrue(File(b, "db.sqlite").exists())
    }

    @Test
    fun missingSqliteReturnsNull() {
        val a = account()
        File(a, "db/db.sqlite").delete()
        assertNull(DbReset.backup(a, 1L))
        assertTrue(File(a, "db/db.sqlite-wal").exists())
    }

    @Test
    fun failedRenameRestoresEverything() {
        val a = account()
        var n = 0
        val r = DbReset.backup(a, 9L) { x, y -> if (++n == 2) false else x.renameTo(y) }
        assertNull(r)
        val db = File(a, "db")
        assertEquals("main", File(db, "db.sqlite").readText())
        assertEquals("wal", File(db, "db.sqlite-wal").readText())
        assertEquals("shm", File(db, "db.sqlite-shm").readText())
        assertTrue(File(db, "td.binlog").exists())
    }

    @Test
    fun restorePutsFilesBack() {
        val a = account()
        val b = assertNotNull(DbReset.backup(a, 7L))
        File(a, "db/db.sqlite").writeText("fresh")
        assertTrue(DbReset.restore(a, b))
        val db = File(a, "db")
        assertEquals("main", File(db, "db.sqlite").readText())
        assertEquals("wal", File(db, "db.sqlite-wal").readText())
        assertEquals("shm", File(db, "db.sqlite-shm").readText())
    }

    @Test
    fun emptyFilesKeepsTheFolder() {
        val a = account()
        val f = File(a, "files")
        File(f, "x/y").mkdirs()
        File(f, "x/y/z.bin").writeText("z")
        File(f, "a.bin").writeText("a")
        DbReset.emptyFiles(a)
        assertTrue(f.isDirectory)
        assertEquals(0, f.listFiles()!!.size)
    }

    @Test
    fun purgeDeletesOnlyOldBackups() {
        val a = account()
        val now = 10 * DbReset.BACKUP_KEEP_MS
        val old = File(a, "db-reset-${now - DbReset.BACKUP_KEEP_MS - 1}").apply { mkdirs() }
        val edge = File(a, "db-reset-${now - DbReset.BACKUP_KEEP_MS}").apply { mkdirs() }
        val fresh = File(a, "db-reset-${now - 1000}").apply { mkdirs() }
        File(old, "db.sqlite").writeText("x")
        val other = File(a, "db-reset-junk").apply { mkdirs() }
        assertEquals(1, DbReset.purgeOldBackups(a, now))
        assertFalse(old.exists())
        assertTrue(edge.exists())
        assertTrue(fresh.exists())
        assertTrue(other.exists())
        assertTrue(File(a, "db").exists())
    }

    @Test
    fun readLastToleratesGarbage() {
        val root = tmp()
        File(root, "tdlib").mkdirs()
        File(root, "tdlib/db-reset-last.txt").writeText("not a number\u0000")
        assertEquals(0L, DbReset.readLast(root))
    }
}
