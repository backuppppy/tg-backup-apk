package org.tgbackup.app.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** An official release of the app: tag `v<version>` or `v<version>-build.<build>`, with its APK. */
data class AppRelease(
    val version: String,
    /** The CI run number from the tag; 0 when the tag has none. */
    val build: Int,
    val notes: String,
    val apkUrl: String,
    val size: Long,
    /** The asset's `digest` (`sha256:<hex>`) as lowercase hex; null when GitHub gave none (then only the size is checked). */
    val sha256: String?,
)

private val TAG = Regex("""^v(\d+(?:\.\d+)*)(?:-build\.(\d+))?$""")
private val SHA256 = Regex("""^sha256:([0-9a-fA-F]{64})$""")
private val json = Json { ignoreUnknownKeys = true }

/** A `releases/latest` answer, or null when it is not one we can offer (another tag form, no APK, not JSON). */
fun parseAppLatest(text: String): AppRelease? = runCatching {
    val o = json.parseToJsonElement(text).jsonObject
    val m = TAG.matchEntire(o.string("tag_name") ?: return null) ?: return null
    val build = m.groupValues[2].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: return null } ?: 0
    val asset = o["assets"]?.jsonArray?.map { it.jsonObject }?.firstOrNull { (it.string("name") ?: "").endsWith(".apk") }
        ?: return null
    AppRelease(
        version = m.groupValues[1],
        build = build,
        notes = o.string("body") ?: "",
        apkUrl = asset.string("browser_download_url") ?: return null,
        size = asset["size"]?.jsonPrimitive?.longOrNull ?: return null,
        sha256 = asset.string("digest")?.let { SHA256.matchEntire(it)?.groupValues?.get(1)?.lowercase() },
    )
}.getOrNull()

private fun JsonObject.string(key: String): String? = runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

/** Whether [candidate] is a higher version than [current], part by part as numbers (2.10.0 > 2.9.9; a missing part is 0). */
fun isNewerVersion(current: String, candidate: String): Boolean {
    val a = current.split('.').map { it.toIntOrNull() ?: 0 }
    val b = candidate.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return y > x
    }
    return false
}

/**
 * Whether [release] is newer than this app ([version], CI run [build]): a higher version, or the same version from a
 * later run. A local build (0) cannot compare runs, so it is offered only a higher version.
 */
fun isNewerRelease(version: String, build: Int, release: AppRelease): Boolean =
    isNewerVersion(version, release.version) ||
        (build > 0 && release.version == version && release.build > build)

/** "עדכון חדש ל-TG Backup: גרסה X · בנייה N (Y MB)", the build only when the tag has one; Y to one decimal. */
fun updateLine(release: AppRelease): String {
    val mb = Math.round(release.size / 104_857.6) / 10.0
    val size = if (mb % 1.0 == 0.0) mb.toLong().toString() else mb.toString()
    val build = if (release.build > 0) " · בנייה ${release.build}" else ""
    return "עדכון חדש ל-TG Backup: גרסה ${release.version}$build ($size MB)"
}
