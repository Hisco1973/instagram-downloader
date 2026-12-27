package com.socialgrab.app.ui.settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.1.35 (richiesta di Ale): login Threads separato, sotto al login
 * Instagram nelle Impostazioni. L'account e' quello Instagram, la sessione
 * e' salvata sul dominio threads.com (dal v1.1.69 Meta ha spostato Threads
 * dal .net al .com) e serve per ritentare i post che da
 * anonimi non idratano i media.
 */
@Composable
fun ThreadsAccountCard(viewModel: SettingsViewModel) {
    val threadsLoggedIn by viewModel.threadsLoggedIn.collectAsState()
    val ctx = LocalContext.current
    SettingsCard("Account Threads") {
        Text(
            if (threadsLoggedIn) {
                "Accesso effettuato. I post Threads che non si aprono da anonimi vengono ritentati con questa sessione."
            } else {
                "Non connesso. L'account e' quello di Instagram: accedi una volta e i post Threads che non si scaricano da anonimi vengono ritentati con questa sessione."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (threadsLoggedIn) {
                // v1.1.71 (richiesta di Ale): controllo VERO della sessione
                // lato server, PRIMA del pulsante Disconnetti
                val threadsCheck by viewModel.threadsSessionCheck.collectAsState()
                TextButton(
                    onClick = { viewModel.checkThreadsSession() },
                    enabled = threadsCheck !is SettingsViewModel.SessionCheckUi.Checking
                ) { Text("Controlla sessione") }
                // v1.1.72 (richiesta di Ale): apre la home di Threads nel
                // browser dell'app coi cookie di sessione: verifica a occhio
                TextButton(onClick = {
                    ctx.startActivity(
                        Intent(ctx, SessionViewActivity::class.java)
                            .putExtra(SessionViewActivity.EXTRA_URL, "https://www.threads.com/")
                            .putExtra(SessionViewActivity.EXTRA_COOKIES, com.socialgrab.app.net.ThreadsSession.get(ctx).rawCookies() ?: "")
                            .putExtra(SessionViewActivity.EXTRA_COOKIE_HOST, "threads.com")
                    )
                }) { Text("Apri pagina") }
                TextButton(onClick = { viewModel.logoutThreads() }) { Text("Disconnetti") }
            } else {
                TextButton(onClick = {
                    ctx.startActivity(Intent(ctx, ThreadsLoginActivity::class.java))
                }) { Text("Accedi (pagina Threads)") }
            }
        }
    }
}

/**
 * v1.1.35 (richiesta di Ale: "salva TUTTO DI TUTTO"): backup completo
 * dell'app in un unico file .sgbackup. L'import riconosce il file dal
 * manifest e chiede cosa fare con i post duplicati (sovrascrivi o salta,
 * uno alla volta o in blocco, col numero totale dei duplicati).
 */
@Composable
fun BackupSection(viewModel: SettingsViewModel) {
    val state by viewModel.backupState.collectAsState()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> if (uri != null) viewModel.exportBackup(uri) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.importBackup(uri) }

    SettingsCard("Backup completo") {
        Text(
            "Esporta tutto l'archivio (post, didascalie, foto, video, categorie, errori), tutte le impostazioni e le sessioni Instagram e Threads in un unico file .sgbackup. Il file si reimporta da qui, anche su un telefono nuovo.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                val name = "SocialGrab_backup_" +
                    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date()) +
                    ".sgbackup"
                exportLauncher.launch(name)
            }) { Text("Esporta backup") }
            TextButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text("Importa backup") }
        }
        if (state is SettingsViewModel.BackupState.Working) {
            Text(
                "Operazione in corso, un attimo...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    val dup = state as? SettingsViewModel.BackupState.Duplicates
    if (dup != null) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelImport() },
            title = { Text("Duplicato " + (dup.index + 1) + " di " + dup.total) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Questo post esiste gia' nell'archivio (in totale: " + dup.total + " duplicati).")
                    Text("Autore: " + dup.author, fontWeight = FontWeight.Bold)
                    if (dup.caption.isNotBlank()) {
                        val shown = if (dup.caption.length > 120) dup.caption.take(120) + "..." else dup.caption
                        Text("Didascalia: " + shown)
                    }
                    Text(dup.url, style = MaterialTheme.typography.bodySmall)
                    Text("Sovrascrivo la versione del backup o salto questo post?")
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { viewModel.decideDuplicate(true) }) { Text("Sovrascrivi") }
                    TextButton(onClick = { viewModel.decideAll(true) }) { Text("Sovrascrivi tutti") }
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { viewModel.decideDuplicate(false) }) { Text("Salta") }
                    TextButton(onClick = { viewModel.decideAll(false) }) { Text("Salta tutti") }
                }
            }
        )
    }
}
