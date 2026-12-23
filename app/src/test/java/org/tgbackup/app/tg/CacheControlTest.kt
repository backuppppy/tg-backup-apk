package org.tgbackup.app.tg

import kotlinx.serialization.json.Json
import org.tgbackup.app.data.CacheSettings
import org.tgbackup.app.data.Config
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CacheControlTest {
    private val mb = CacheLimit.MB

    @Test
    fun theLimitIsKeptInItsRange() {
        assertEquals(CacheLimit.MIN_MB, CacheLimit.clampMb(10))
        assertEquals(2048L, CacheLimit.clampMb(2048))
        assertEquals(CacheLimit.MAX_MB, CacheLimit.clampMb(Long.MAX_VALUE))
        assertEquals(1024 * mb, CacheLimit.bytes(1024))
    }

    @Test
    fun mediaMakesRoomForTheDb() {
        val limit = 1024 * mb
        assertEquals(624 * mb, CacheLimit.mediaTarget(limit, 400 * mb))
        assertEquals(0L, CacheLimit.mediaTarget(limit, 2000 * mb), "a db over the limit leaves no room for media")
        assertFalse(CacheLimit.mediaOver(limit, 600 * mb, 400 * mb), "together under the limit")
        assertTrue(CacheLimit.mediaOver(limit, 700 * mb, 400 * mb))
        assertTrue(CacheLimit.mediaOver(limit, 10 * mb, 2000 * mb), "the db alone is over it: all media may go")
        assertFalse(CacheLimit.mediaOver(limit, 0, 2000 * mb), "no media to delete; the db waits for its reset")
    }

    @Test
    fun theDiskIsMeasuredPerKind() {
        val a = File(Files.createTempDirectory("cache").toFile(), "tdlib/1").apply { mkdirs() }
        File(a, "db").mkdirs()
        File(a, "db/td.binlog").writeBytes(ByteArray(7)) // the login: never counted
        File(a, "db/db.sqlite").writeBytes(ByteArray(100))
        File(a, "db/db.sqlite-wal").writeBytes(ByteArray(20))
        File(a, "files/videos").mkdirs()
        File(a, "files/videos/a.mp4").writeBytes(ByteArray(300))
        File(a, "files/b.jpg").writeBytes(ByteArray(50))
        File(a, "db-reset-123").mkdirs()
        File(a, "db-reset-123/db.sqlite").writeBytes(ByteArray(40))
        File(a, "db-reset-last.txt").writeText("123")
        assertEquals(120L, CacheMeasure.db(a))
        assertEquals(350L, CacheMeasure.media(a))
        assertEquals(40L, CacheMeasure.backups(a))
        // The whole folder: the login and the stamp file count too.
        assertEquals(120L + 7 + 350 + 40 + 3, CacheMeasure.all(a))
        // A missing directory is 0, never an error.
        assertEquals(0L, CacheMeasure.media(File(a, "nothing")))
    }

    @Test
    fun theReportSumsWhatEachAccountTakes() {
        val r = CacheReport(
            limitMb = 512,
            accounts = listOf(
                AccountCache("a", "A", false, 10 * mb, 300 * mb, 0),
                AccountCache("b", "B", true, 5 * mb, 1 * mb, 2 * mb),
            ),
        )
        assertEquals(15 * mb, r.mediaBytes)
        assertEquals(301 * mb, r.dbBytes)
        assertEquals(2 * mb, r.backupBytes)
        assertEquals(310 * mb, r.accounts[0].totalBytes)
        assertEquals(8 * mb, r.accounts[1].totalBytes)
        assertEquals(318 * mb, r.accountsBytes)
    }

    @Test
    fun bytesReadAsMbOrGb() {
        assertEquals("320MB", formatBytes(320 * mb))
        assertEquals("1.5GB", formatBytes(1536 * mb))
        assertEquals("0MB", formatBytes(-5))
    }

    @Test
    fun aConfigWithoutTheSettingGetsTheOldLimit() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString(Config.serializer(), """{"accounts":[],"jobs":[]}""")
        assertEquals(CacheSettings(1024), old.cache)
        assertEquals(CacheLimit.DEFAULT_MB, old.cache.perAccountMb)
    }

    @Test
    fun theCleanProgressReadsAsItGoesAndAtTheEnd() {
        assertEquals("", cleanProgressText(CacheCleanState()))
        val going = CacheCleanState(running = true, done = 2, total = 19, current = "שני", files = 40, freedBytes = 1536 * mb)
        assertEquals("מנקה את שני (3/19) — נמחקו עד עכשיו 1.5GB (40 קבצים)", cleanProgressText(going))
        val ended = going.copy(
            running = false, done = 19, current = null, finishedAt = 5,
            accounts = listOf(CacheCleanAccount("שני", 1536 * mb), CacheCleanAccount("A", 0), CacheCleanAccount("B", 0, skipped = true)),
        )
        assertEquals("הניקוי הסתיים — נמחקו 1.5GB (40 קבצים) מ-1 חשבונות", cleanProgressText(ended))
    }

    @Test
    fun aCleanWithNoAccountsEndsAtOnce() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("clean").toFile()
        val m = AccountManager(root, org.tgbackup.app.engine.LogBus(root))
        val s = m.cleanCacheNow { 7L }
        assertFalse(s.running)
        assertEquals(0, s.total)
        assertEquals(7L, s.finishedAt)
        assertEquals(s, m.cacheClean.value)
        assertEquals("אין מה למחוק — אין קבצי מדיה באף חשבון", cleanProgressText(s))
    }

    @Test
    fun onlyAnAccountWithMediaIsWorthACleaning() {
        assertFalse(CacheClean.worthCleaning(0))
        assertFalse(CacheClean.worthCleaning(1_048_575))
        assertTrue(CacheClean.worthCleaning(1_048_576))
    }
}
