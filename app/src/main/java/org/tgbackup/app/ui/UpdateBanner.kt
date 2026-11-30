package org.tgbackup.app.ui

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.tgbackup.app.update.AppUpdater
import org.tgbackup.app.update.MSG_ALLOW_INSTALLS
import org.tgbackup.app.update.updateLine

/** The update banner above the tabs: shown only while [updater] offers a newer official release. */
@Composable
fun UpdateBanner(updater: AppUpdater) {
    val state by updater.state.collectAsState()
    val offer = state ?: return
    val context = LocalContext.current
    val toast = LocalToast.current
    var notesOpen by remember(offer.release) { mutableStateOf(false) }
    val install = {
        if (updater.needsInstallPermission()) {
            (context as? Activity)?.let { updater.openInstallPermission(it) }
            toast(MSG_ALLOW_INSTALLS)
        } else {
            updater.downloadAndInstall()
        }
    }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(updateLine(offer.release), style = MaterialTheme.typography.bodyMedium)
            when (offer.phase) {
                "downloading" -> {
                    Text("מוריד… ${offer.progress}%", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { offer.progress / 100f }, modifier = Modifier.fillMaxWidth())
                }
                "error" -> {
                    Text(offer.error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = install) { Text("נסה שוב") }
                        TextButton(onClick = { updater.snooze() }) { Text("אחר כך") }
                    }
                }
                else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = install) { Text("עדכן עכשיו") }
                    if (offer.release.notes.isNotBlank()) {
                        TextButton(onClick = { notesOpen = !notesOpen }) { Text("מה חדש") }
                    }
                    TextButton(onClick = { updater.snooze() }) { Text("אחר כך") }
                }
            }
            if (notesOpen) Text(offer.release.notes, style = MaterialTheme.typography.bodySmall)
        }
    }
}
