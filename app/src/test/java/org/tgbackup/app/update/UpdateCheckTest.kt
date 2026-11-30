package org.tgbackup.app.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateCheckTest {
    private fun latest(tag: String, assets: String) = """
        {"tag_name": "$tag", "prerelease": false, "body": "מה חדש", "assets": [$assets]}
    """.trimIndent()

    private fun asset(name: String, digest: String? = null) = """
        {"name": "$name", "size": 52428800,
         "browser_download_url": "https://github.com/backuppppy/tg-backup-apk/releases/download/x/$name"
         ${digest?.let { ""","digest": "$it"""" } ?: ""}}
    """.trimIndent()

    @Test
    fun parsesAnOfficialReleaseWithItsApkAndDigest() {
        val hex = "ab".repeat(32)
        val r = parseAppLatest(latest("v2.2.40", asset("notes.txt") + "," + asset("tgbackup-2.2.40.apk", "sha256:$hex")))!!
        assertEquals("2.2.40", r.version)
        assertEquals(0, r.build)
        assertEquals("מה חדש", r.notes)
        assertEquals("https://github.com/backuppppy/tg-backup-apk/releases/download/x/tgbackup-2.2.40.apk", r.apkUrl)
        assertEquals(52_428_800L, r.size)
        assertEquals(hex, r.sha256)
    }

    @Test
    fun aTagWithABuildNumberParsesIt() {
        val r = parseAppLatest(latest("v2.2.37-build.120", asset("tgbackup-2.2.37-build.120.apk")))!!
        assertEquals("2.2.37", r.version)
        assertEquals(120, r.build)
        assertNull(r.sha256)
    }

    @Test
    fun noApkAssetOrAnotherTagIsNotOffered() {
        assertNull(parseAppLatest(latest("v2.2.40", asset("notes.txt"))))
        assertNull(parseAppLatest(latest("v2.2.40", "")))
        assertNull(parseAppLatest(latest("release-2", asset("a.apk"))))
        assertNull(parseAppLatest(latest("v2.2.40-beta", asset("a.apk"))))
        assertNull(parseAppLatest("not json"))
    }

    @Test
    fun aDigestThatIsNotSha256IsIgnored() {
        assertNull(parseAppLatest(latest("v2.2.40", asset("a.apk", "md5:1234")))!!.sha256)
    }

    @Test
    fun versionsCompareNumericallyPartByPart() {
        assertFalse(isNewerVersion("2.2.37", "2.2.36"))
        assertFalse(isNewerVersion("2.2.37", "2.2.37"))
        assertTrue(isNewerVersion("2.2.37", "2.2.40"))
        assertTrue(isNewerVersion("2.9.9", "2.10.0"))
        assertFalse(isNewerVersion("2.10.0", "2.9.9"))
        assertTrue(isNewerVersion("2.2", "2.2.1"))
    }

    private fun release(version: String, build: Int) = AppRelease(version, build, "", "u", 1, null)

    @Test
    fun theSameVersionWithAHigherBuildIsNewer() {
        assertTrue(isNewerRelease("2.2.37", 120, release("2.2.37", 121)))
        assertFalse(isNewerRelease("2.2.37", 120, release("2.2.37", 120)))
        assertFalse(isNewerRelease("2.2.37", 120, release("2.2.37", 0)))
        assertTrue(isNewerRelease("2.2.37", 120, release("2.2.38", 0)))
        assertFalse(isNewerRelease("2.2.37", 120, release("2.2.36", 500)))
    }

    @Test
    fun aLocalBuildIsOnlyOfferedAHigherVersion() {
        assertFalse(isNewerRelease("2.2.37", 0, release("2.2.37", 121)))
        assertTrue(isNewerRelease("2.2.37", 0, release("2.2.38", 0)))
    }

    @Test
    fun theBannerLineNamesTheVersionTheBuildAndTheSize() {
        assertEquals("עדכון חדש ל-TG Backup: גרסה 2.2.40 (50 MB)", updateLine(AppRelease("2.2.40", 0, "", "u", 52_428_800, null)))
        assertEquals(
            "עדכון חדש ל-TG Backup: גרסה 2.2.37 · בנייה 121 (1.5 MB)",
            updateLine(AppRelease("2.2.37", 121, "", "u", 1_572_864, null)),
        )
    }
}
