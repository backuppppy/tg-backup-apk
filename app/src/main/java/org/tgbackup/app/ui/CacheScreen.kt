@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.tgbackup.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tgbackup.app.App
import org.tgbackup.app.tg.AccountCache
import org.tgbackup.app.tg.CacheCleanAccount
import org.tgbackup.app.tg.CacheClean
import org.tgbackup.app.tg.CacheCleanState
import org.tgbackup.app.tg.CacheLimit
import org.tgbackup.app.tg.CacheReport

// This screen counts as Android's own settings do: 1GB = 1000MB = 1,000,000,000 bytes, so "האפליקציה תופסת" here
// reads as Android's app storage page. The limit is still kept (and enforced) in the engine's MB of 1,048,576 bytes;
// only its field and its texts here are in these units.
private const val KB_DEC = 1_000L
private const val MB_DEC = 1_000_000L
private const val GB_DEC = 1_000_000_000L

/** A number with up to two decimals, without trailing zeros: 1.07, 1.5, 2. */
internal fun decimalText(n: Double): String =
    String.format(java.util.Locale.ROOT, "%.2f", n).trimEnd('0').trimEnd('.')

/** "7.12GB" / "320MB" / "12KB", as Android shows sizes. */
internal fun sizeText(bytes: Long): String {
    val b = bytes.coerceAtLeast(0)
    return when {
        b >= GB_DEC -> "${decimalText(b.toDouble() / GB_DEC)}GB"
        b >= MB_DEC -> "${b / MB_DEC}MB"
        b > 0 -> "${(b + KB_DEC - 1) / KB_DEC}KB"
        else -> "0MB"
    }
}

/** The field's limit, in the engine's MB (1,048,576 bytes), from a number in Android's MB or GB; null when not positive. */
internal fun limitMbOf(text: String, gb: Boolean): Long? {
    val n = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
    if (n <= 0 || n.isNaN() || n.isInfinite()) return null
    return Math.round(n * (if (gb) GB_DEC else MB_DEC) / CacheLimit.MB)
}

/** The field's starting text and unit for a saved limit (engine MB), in Android's units: 1024 → "1.07" GB. */
internal fun limitFieldOf(savedMb: Long): Pair<String, Boolean> {
    val bytes = savedMb * CacheLimit.MB
    return if (bytes >= GB_DEC) decimalText(bytes.toDouble() / GB_DEC) to true else Math.round(bytes.toDouble() / MB_DEC).toString() to false
}

/** "נקה מטמון עכשיו" as it goes and at its end, in this screen's units; "" before any clean (as the engine's cleanProgressText). */
internal fun cleanText(s: CacheCleanState): String = when {
    s.running -> "מנקה${s.current?.let { " את $it" } ?: ""} (${minOf(s.done + 1, s.total)}/${s.total}) — נמחקו עד עכשיו ${sizeText(s.freedBytes)} (${s.files} קבצים)"
    s.finishedAt > 0 && s.total == 0 -> "אין מה למחוק — אין קבצי מדיה באף חשבון"
    s.finishedAt > 0 -> "הניקוי הסתיים — נמחקו ${sizeText(s.freedBytes)} (${s.files} קבצים) מ-${s.accounts.count { it.freedBytes > 0 }} חשבונות"
    else -> ""
}

/** One account's line: what it takes now, of its limit (media and db together), and of what. */
internal fun accountLine(a: AccountCache, limitMb: Long): String {
    val parts = buildList {
        add("מדיה ${sizeText(a.mediaBytes)}")
        add("מסד הודעות ${sizeText(a.dbBytes)}")
        if (a.backupBytes > 0) add("גיבוי איפוס ${sizeText(a.backupBytes)}")
    }
    // The limit is for media and db together; a reset backup goes by itself after 24 hours.
    val over = if (a.mediaBytes + a.dbBytes > limitMb * CacheLimit.MB) " ⚠️ מעל המגבלה" else ""
    return "${a.tag} — ${sizeText(a.totalBytes)} מתוך ${sizeText(limitMb * CacheLimit.MB)}$over (${parts.joinToString(" · ")})"
}

/** One account's line in "נקה מטמון עכשיו": what it freed, or that it was left. */
internal fun cleanAccountLine(a: CacheCleanAccount): String =
    if (a.skipped) "${a.tag} — לא נוקה (לא מחובר, באמצע רענון או שגיאה)" else "${a.tag} — נמחקו ${sizeText(a.freedBytes)}"

/**
 * Settings → מטמון: the data folder on the phone now, what each account takes (largest first) against the limit, the
 * limit itself (media and message db together, in MB or GB) and "נקה מטמון עכשיו" (media goes, which loses no app
 * data). The login (td.binlog) is never touched.
 */
@Composable
fun CacheScreen(onClose: () -> Unit) {
    val app = App.instance
    val saved = app.store.config.value.cache.perAccountMb
    val field = remember { limitFieldOf(saved) }
    var gb by remember { mutableStateOf(field.second) }
    var text by remember { mutableStateOf(field.first) }
    var error by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<CacheReport?>(null) }
    var confirmClean by remember { mutableStateOf(false) }
    // "נקה מטמון עכשיו" as it goes (after each account: TDLib deletes an account's files in one call). When it ends
    // (and when the screen opens) the sizes are measured again, so the lines and totals show what is left.
    val clean by app.accounts.cacheClean.collectAsState()
    LaunchedEffect(clean.finishedAt) { report = withContext(Dispatchers.IO) { app.accounts.cacheReport() } }
    // The snackbar is under this full-screen dialog: what happened is written here instead.
    var status by remember { mutableStateOf<String?>(null) }
    val say: (String) -> Unit = { status = it }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("מטמון", style = MaterialTheme.typography.titleLarge)
                val r = report
                val shownLimit = limitMbOf(text, gb) ?: saved
                if (r == null) {
                    Text("מודד…")
                } else {
                    Text("האפליקציה תופסת עכשיו בטלפון: ${sizeText(r.diskBytes)}", fontWeight = FontWeight.SemiBold)
                    Text(
                        "מתוך זה החשבונות: ${sizeText(r.accountsBytes)} — מדיה שאפשר למחוק בלי לאבד נתונים ${sizeText(r.mediaBytes)}" +
                            " · מסדי הודעות ${sizeText(r.dbBytes)}" +
                            if (r.backupBytes > 0) " · גיבויי איפוס (נמחקים לבד אחרי 24 שעות) ${sizeText(r.backupBytes)}" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("כמה כל חשבון תופס עכשיו", style = MaterialTheme.typography.titleMedium)
                    for (a in r.accounts) Text(accountLine(a, shownLimit), style = MaterialTheme.typography.bodySmall)
                    // The button is for media to delete: with none, it is off and says so.
                    val cleanable = r.accounts.count { CacheClean.worthCleaning(it.mediaBytes) }
                    OutlinedButton(onClick = { confirmClean = true }, enabled = !clean.running && cleanable > 0) { Text("נקה מטמון עכשיו") }
                    if (cleanable == 0 && !clean.running) {
                        Text("אין מה למחוק — אין קבצי מדיה באף חשבון", style = MaterialTheme.typography.bodySmall)
                    }
                }
                val progress = cleanText(clean)
                if (progress.isNotEmpty()) {
                    Text(progress, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    for (a in clean.accounts) Text(cleanAccountLine(a), style = MaterialTheme.typography.bodySmall)
                }

                Text("מגבלה", style = MaterialTheme.typography.titleMedium)
                Text("כמה כל חשבון יכול לשמור (מדיה ומסד הודעות יחד)", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; error = null },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(selected = !gb, onClick = { gb = false }, label = { Text("MB") })
                    FilterChip(selected = gb, onClick = { gb = true }, label = { Text("GB") })
                }
                Text(
                    "כשחשבון עובר את המגבלה נמחקת קודם המדיה הישנה. אם מסד ההודעות לבד עובר אותה, הוא מתאפס ברענון הבא " +
                        "(לכל היותר פעם ביום לכל חשבון, עם גיבוי ל-24 שעות). ההתחברות לא נמחקת לעולם.",
                    style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                status?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val mb = limitMbOf(text, gb)
                        error = when {
                            mb == null -> "צריך מספר חיובי"
                            mb < CacheLimit.MIN_MB -> "לפחות ${sizeText(CacheLimit.MIN_MB * CacheLimit.MB)}"
                            mb > CacheLimit.MAX_MB -> "לכל היותר ${sizeText(CacheLimit.MAX_MB * CacheLimit.MB)}"
                            else -> null
                        }
                        if (error == null && mb != null) {
                            app.store.updateConfig { it.copy(cache = it.cache.copy(perAccountMb = mb)) }
                            say("נשמר")
                        }
                    }) { Text("שמור") }
                    TextButton(onClick = onClose) { Text("סגור") }
                }
            }
        }
    }

    if (confirmClean) {
        AlertDialog(
            onDismissRequest = { confirmClean = false },
            title = { Text("ניקוי מטמון") },
            text = {
                Text(
                    "יימחקו קבצי המדיה של ${report?.accounts?.count { CacheClean.worthCleaning(it.mediaBytes) } ?: 0} חשבונות שיש בהם מדיה (עד ${sizeText(report?.mediaBytes ?: 0)}). המשימות ממשיכות לרוץ, " +
                        "וקבצים שנגעו בהם בשעתיים האחרונות נשארים. מסד ההודעות וההתחברות לא נמחקים.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClean = false
                    status = null
                    // On the app's scope: closing this screen does not stop the clean.
                    app.scope.launch { app.accounts.cleanCacheNow() }
                }) { Text("אישור") }
            },
            dismissButton = { TextButton(onClick = { confirmClean = false }) { Text("ביטול") } },
        )
    }
}
