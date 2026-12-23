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
import org.tgbackup.app.tg.CacheLimit
import org.tgbackup.app.tg.CacheReport
import org.tgbackup.app.tg.cleanProgressText
import org.tgbackup.app.tg.formatBytes

/** The field's MB from a number and a unit; null when it is not a positive number. */
internal fun limitMbOf(text: String, gb: Boolean): Long? {
    val n = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
    if (n <= 0 || n.isNaN() || n.isInfinite()) return null
    return Math.round(if (gb) n * 1024 else n)
}

/** One account's line: what it takes now, of its limit (media and db together), and of what. */
internal fun accountLine(a: AccountCache, limitMb: Long): String {
    val parts = buildList {
        add("מדיה ${formatBytes(a.mediaBytes)}")
        add("מסד הודעות ${formatBytes(a.dbBytes)}")
        if (a.backupBytes > 0) add("גיבוי איפוס ${formatBytes(a.backupBytes)}")
    }
    // The limit is for media and db together; a reset backup goes by itself after 24 hours.
    val over = if (a.mediaBytes + a.dbBytes > limitMb * CacheLimit.MB) " ⚠️ מעל המגבלה" else ""
    return "${a.tag} — ${formatBytes(a.totalBytes)} מתוך ${formatBytes(limitMb * CacheLimit.MB)}$over (${parts.joinToString(" · ")})"
}

/** One account's line in "נקה מטמון עכשיו": what it freed, or that it was left. */
internal fun cleanAccountLine(a: CacheCleanAccount): String =
    if (a.skipped) "${a.tag} — לא נוקה (לא מחובר, באמצע רענון או שגיאה)" else "${a.tag} — נמחקו ${formatBytes(a.freedBytes)}"

/**
 * Settings → מטמון: the data folder on the phone now, what each account takes (largest first) against the limit, the
 * limit itself (media and message db together, in MB or GB) and "נקה מטמון עכשיו" (media goes, which loses no app
 * data). The login (td.binlog) is never touched.
 */
@Composable
fun CacheScreen(onClose: () -> Unit) {
    val app = App.instance
    val saved = app.store.config.value.cache.perAccountMb
    var gb by remember { mutableStateOf(saved % 1024 == 0L) }
    var text by remember { mutableStateOf((if (saved % 1024 == 0L) saved / 1024 else saved).toString()) }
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
                    Text("האפליקציה תופסת עכשיו בטלפון: ${formatBytes(r.diskBytes)}", fontWeight = FontWeight.SemiBold)
                    Text(
                        "מתוך זה החשבונות: ${formatBytes(r.accountsBytes)} — מדיה שאפשר למחוק בלי לאבד נתונים ${formatBytes(r.mediaBytes)}" +
                            " · מסדי הודעות ${formatBytes(r.dbBytes)}" +
                            if (r.backupBytes > 0) " · גיבויי איפוס (נמחקים לבד אחרי 24 שעות) ${formatBytes(r.backupBytes)}" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("כמה כל חשבון תופס עכשיו", style = MaterialTheme.typography.titleMedium)
                    for (a in r.accounts) Text(accountLine(a, shownLimit), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { confirmClean = true }, enabled = !clean.running) { Text("נקה מטמון עכשיו") }
                }
                val progress = cleanProgressText(clean)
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
                            mb < CacheLimit.MIN_MB -> "לפחות ${CacheLimit.MIN_MB}MB"
                            mb > CacheLimit.MAX_MB -> "לכל היותר ${CacheLimit.MAX_MB / 1024}GB"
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
                    "יימחקו קבצי המדיה של כל החשבונות (עד ${formatBytes(report?.mediaBytes ?: 0)}). המשימות ממשיכות לרוץ, " +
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
