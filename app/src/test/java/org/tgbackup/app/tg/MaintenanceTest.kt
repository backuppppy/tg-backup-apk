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
    private val LIMIT = CacheLimit.bytes(CacheLimit.DEFAULT_MB)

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
        assertFalse(DbReset.shouldReset(true, LIMIT * 2, LIMIT, 0, 1_000_000_000_000, 0))
        assertFalse(DbReset.shouldReset(false, LIMIT - 1, LIMIT, 0, 1_000_000_000_000, 0))
    }

    @Test
    fun resetAtThreshold() {
        assertTrue(DbReset.shouldReset(false, LIMIT, LIMIT, 0, 1_000_000_000_000, 0))
    }

    @Test
    fun oneResetPerAccountPerDaySurvivesRestart() {
        assertEquals(86_400_000L, DbReset.ACCOUNT_GAP_MS)
        val a = account()
        assertEquals(0L, DbReset.readLast(a))
        DbReset.writeLast(a, 5_000_000L)
        assertTrue(File(a, "db-reset-last.txt").isFile)
        assertEquals(5_000_000L, DbReset.readLast(a))
        val last = DbReset.readLast(a)
        assertFalse(DbReset.shouldReset(false, LIMIT, LIMIT, last, last + DbReset.ACCOUNT_GAP_MS - 1, 0))
        assertTrue(DbReset.shouldReset(false, LIMIT, LIMIT, last, last + DbReset.ACCOUNT_GAP_MS, 0))
    }

    @Test
    fun eachAccountCountsItsOwnResets() {
        val a = account()
        val b = account()
        val t = 1_000_000_000_000L
        DbReset.writeLast(a, t)
        assertEquals(0L, DbReset.readLast(b))
        // Right after a's reset, b may be reset: the gap is no longer one for the whole app.
        assertTrue(DbReset.shouldReset(false, LIMIT, LIMIT, DbReset.readLast(b), t + 1, 0))
        assertFalse(DbReset.shouldReset(false, LIMIT, LIMIT, DbReset.readLast(a), t + 1, 0))
    }

    @Test
    fun aBackupFolderCountsAsTheLastReset() {
        // A reset made before 0.3.8 (or whose stamp write failed) left only its backup folder.
        val a = account()
        assertNotNull(DbReset.backup(a, 7_000_000L))
        assertEquals(7_000_000L, DbReset.readLast(a))
        // The newer of the two wins, and the stamp file is never taken for a backup folder.
        DbReset.writeLast(a, 6_000_000L)
        assertEquals(7_000_000L, DbReset.readLast(a))
        DbReset.writeLast(a, 9_000_000L)
        assertEquals(9_000_000L, DbReset.readLast(a))
        assertEquals(1, DbReset.purgeOldBackups(a, 7_000_000L + DbReset.BACKUP_KEEP_MS + 1))
        assertTrue(File(a, "db-reset-last.txt").isFile)
        assertEquals(9_000_000L, DbReset.readLast(a))
    }

    @Test
    fun aRolledBackAccountIsNotResetForSevenDays() {
        assertEquals(604_800_000L, DbReset.ROLLED_BACK_GAP_MS)
        val a = account()
        assertEquals(0L, DbReset.readRolledBack(a))
        val t = 1_000_000_000_000L
        DbReset.writeRolledBack(a, t)
        assertTrue(File(a, "db-reset-rolled-back.txt").isFile)
        val back = DbReset.readRolledBack(a)
        assertEquals(t, back)
        assertFalse(DbReset.shouldReset(false, LIMIT, LIMIT, 0, t + DbReset.ROLLED_BACK_GAP_MS - 1, back))
        assertTrue(DbReset.shouldReset(false, LIMIT, LIMIT, 0, t + DbReset.ROLLED_BACK_GAP_MS, back))
        // The account's 24-hour gap still applies on its own.
        assertFalse(DbReset.shouldReset(false, LIMIT, LIMIT, t + DbReset.ROLLED_BACK_GAP_MS, t + DbReset.ROLLED_BACK_GAP_MS, back))
        File(a, "db-reset-rolled-back.txt").writeText("junk")
        assertEquals(0L, DbReset.readRolledBack(a))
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
        val r = DbReset.backup(a, 9L, rename = { x, y -> if (x.name == "db.sqlite-wal" && x.parentFile.name == "db") { n++; false } else x.renameTo(y) }, pause = {})
        assertNull(r)
        assertEquals(2, n, "the failed rename was tried twice")
        assertFalse(File(a, "db-reset-9").exists())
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
        val a = account()
        File(a, "db-reset-last.txt").writeText("not a number\u0000")
        assertEquals(0L, DbReset.readLast(a))
    }

    private val sqlite = listOf("db.sqlite", "db.sqlite-wal", "db.sqlite-shm")

    @Test
    fun aRenameIsTriedASecondTime() {
        val a = account()
        val failedOnce = HashSet<String>()
        var paused = 0
        val b = assertNotNull(
            DbReset.backup(a, 3L, rename = { x, y -> if (failedOnce.add(x.name)) false else x.renameTo(y) }, pause = { paused++ }),
        )
        assertEquals(3, paused)
        for (n in sqlite) assertTrue(File(b, n).exists(), n)
    }

    @Test
    fun backupWhoseRollBackFailsCompletesTheReset() {
        val a = account()
        val notes = mutableListOf<String>()
        // The -wal never leaves db/, and db.sqlite never comes back from the backup.
        val b = assertNotNull(
            DbReset.backup(
                a, 5L,
                rename = { x, y ->
                    when {
                        x.name == "db.sqlite-wal" && x.parentFile.name == "db" -> false
                        x.name == "db.sqlite" && x.parentFile.name.startsWith("db-reset-") -> false
                        else -> x.renameTo(y)
                    }
                },
                pause = {},
                note = { notes += it },
            ),
        )
        val db = File(a, "db")
        for (n in sqlite) assertFalse(File(db, n).exists(), "$n must not stay in db/")
        assertEquals("main", File(b, "db.sqlite").readText())
        assertEquals("shm", File(b, "db.sqlite-shm").readText())
        assertTrue(File(db, "td.binlog").exists())
        val note = notes.single()
        assertTrue("האיפוס הושלם" in note, note)
        assertTrue("המסד ב-db ריק" in note, note)
        assertFalse("הוחזר" in note, note)
    }

    @Test
    fun backupWhoseRollBackAndDeleteFailSaysWhatIsLeft() {
        val a = account()
        val notes = mutableListOf<String>()
        val b = DbReset.backup(
            a, 6L,
            rename = { x, y ->
                when {
                    x.name == "db.sqlite-wal" -> false
                    x.name == "db.sqlite" && x.parentFile.name.startsWith("db-reset-") -> false
                    else -> x.renameTo(y)
                }
            },
            delete = { false },
            pause = {},
            note = { notes += it },
        )
        assertNotNull(b)
        assertTrue("ב-db נשארו db.sqlite-wal" in notes.single(), notes.single())
    }

    @Test
    fun restoreStopsAtAFailedDeleteAndEmptiesTheDb() {
        val a = account()
        val b = assertNotNull(DbReset.backup(a, 7L))
        val db = File(a, "db")
        for (n in sqlite) File(db, n).writeText("fresh")
        var renames = 0
        var walDeletes = 0
        val notes = mutableListOf<String>()
        val ok = DbReset.restore(
            a, b,
            rename = { x, y -> renames++; x.renameTo(y) },
            delete = { f -> if (f.name == "db.sqlite-wal" && walDeletes++ == 0) false else f.delete() },
            pause = {},
            note = { notes += it },
        )
        assertFalse(ok)
        assertEquals(0, renames, "nothing is moved after the failed delete")
        for (n in sqlite) assertFalse(File(db, n).exists(), n)
        assertTrue(b.isDirectory, "the backup folder stays")
        assertEquals("main", File(b, "db.sqlite").readText())
        assertTrue("המסד נמחק" in notes.single(), notes.single())
        assertTrue(File(db, "td.binlog").exists())
    }

    @Test
    fun restoreWithAFailedRenameLeavesNoWalWithoutItsDb() {
        val a = account()
        val b = assertNotNull(DbReset.backup(a, 8L))
        val db = File(a, "db")
        File(db, "db.sqlite").writeText("fresh")
        var tries = 0
        val ok = DbReset.restore(
            a, b,
            rename = { x, y -> if (x.name == "db.sqlite-wal") { tries++; false } else x.renameTo(y) },
            pause = {},
        )
        assertFalse(ok)
        assertEquals(2, tries)
        for (n in sqlite) assertFalse(File(db, n).exists(), n)
        assertTrue(File(b, "db.sqlite-wal").exists())
    }

    @Test
    fun restoreOfABackupWithoutTheMainFileEmptiesTheDb() {
        val a = account()
        val b = File(a, "db-reset-1").apply { mkdirs() }
        File(b, "db.sqlite-wal").writeText("orphan")
        val db = File(a, "db")
        assertFalse(DbReset.restore(a, b, pause = {}))
        for (n in sqlite) assertFalse(File(db, n).exists(), n)
        assertTrue(File(b, "db.sqlite-wal").exists())
    }

    @Test
    fun restoreRetriesARenameOnce() {
        val a = account()
        val b = assertNotNull(DbReset.backup(a, 9L))
        val failedOnce = HashSet<String>()
        assertTrue(DbReset.restore(a, b, rename = { x, y -> if (failedOnce.add(x.name)) false else x.renameTo(y) }, pause = {}))
        assertEquals("main", File(a, "db/db.sqlite").readText())
        assertFalse(b.exists())
    }

    @Test
    fun anIdleAccountOverTheCacheLimitIsRefreshedWithoutWaitingADay() {
        assertEquals(IdleRefresh.CACHE_REASON, IdleRefresh.reason(dbResetDue = true, instanceAgeMs = 0))
        assertEquals(IdleRefresh.CACHE_REASON, IdleRefresh.reason(dbResetDue = true, instanceAgeMs = IdleRefresh.AGE_MS))
        assertEquals(IdleRefresh.AGE_REASON, IdleRefresh.reason(dbResetDue = false, instanceAgeMs = IdleRefresh.AGE_MS))
        assertEquals(null, IdleRefresh.reason(dbResetDue = false, instanceAgeMs = IdleRefresh.AGE_MS - 1))
    }
}
