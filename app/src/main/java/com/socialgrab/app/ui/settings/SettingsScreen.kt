package com.socialgrab.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.update.UpdateBus
import com.socialgrab.app.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import com.socialgrab.app.ui.theme.ThemeMode
import kotlinx.coroutines.flow.collectLatest

@Composable
fun SettingsScreen(onThemeChanged: (ThemeMode) -> Unit) {
    val viewModel: SettingsViewModel = viewModel { SettingsViewModel() }
    val loggedIn by viewModel.loggedIn.collectAsState()
    val username by viewModel.username.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    var showLogin by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

    val themeMode by viewModel.themeMode.collectAsState()

    LaunchedEffect(Unit) {
        onThemeChanged(themeMode)
        viewModel.events.collectLatest { snackbar.showSnackbar(it) }
    }
    LaunchedEffect(themeMode) { onThemeChanged(themeMode) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Impostazioni",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )

            SettingsCard("Account Instagram") {
                if (loggedIn) {
                    Text(
                        "Accesso effettuato${username?.let { " come $it" } ?: ""}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row {
                        TextButton(onClick = { viewModel.logout() }) { Text("Disconnetti") }
                    }
                } else {
                    Text(
                        "Non connesso. Accedi per scaricare storie e contenuti privati a cui hai accesso.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { showLogin = true }) { Text("Accedi") }
                }
            }

            SettingsCard("Tema") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = themeMode == ThemeMode.SCURO,
                        onClick = { viewModel.setTheme(ThemeMode.SCURO) },
                        label = { Text("Scuro") }
                    )
                    FilterChip(
                        selected = themeMode == ThemeMode.CHIARO,
                        onClick = { viewModel.setTheme(ThemeMode.CHIARO) },
                        label = { Text("Chiaro") }
                    )
                    FilterChip(
                        selected = themeMode == ThemeMode.SISTEMA,
                        onClick = { viewModel.setTheme(ThemeMode.SISTEMA) },
                        label = { Text("Sistema") }
                    )
                }
            }

            SettingsCard("Qualità download") {
                Text(
                    "I media vengono sempre scaricati in qualità originale: massima risoluzione, codec invariato, nessuna ricompressione.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsCard("Cartelle di destinazione") {
                Text(
                    "Galleria: Immagini/Film SocialGrab · Download: Download/SocialGrab. Le cartelle sono create automaticamente al salvataggio.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsCard("Log diagnostico") {
                Text(
                    "Ogni operazione dell'app (richieste, risposte dei server, media trovati, errori) viene registrata in un log progressivo. Esportalo in un file .txt nella cartella Download e invialo per diagnosticare i problemi.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val scope2 = rememberCoroutineScope()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        scope2.launch {
                            val ok = withContext(Dispatchers.IO) {
                                AppLogger.exportToDownloads(SocialGrabApp.get())
                            }
                            snackbar.showSnackbar(
                                if (ok) "Log esportato in Download/socialgrab_log.txt"
                                else "Log vuoto o esportazione non riuscita"
                            )
                        }
                    }) { Text("Esporta log (.txt)") }
                    TextButton(onClick = {
                        scope2.launch {
                            withContext(Dispatchers.IO) { AppLogger.clear(SocialGrabApp.get()) }
                            snackbar.showSnackbar("Log svuotato")
                        }
                    }) { Text("Svuota log") }
                }
            }

            SettingsCard("Aggiornamenti") {
                Text(
                    "Versione installata: ${BuildConfig.VERSION_NAME}. L'app controlla automaticamente le nuove versioni all'avvio; da qui puoi forzare la verifica.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val scope = rememberCoroutineScope()
                TextButton(onClick = {
                    scope.launch {
                        when (val result = withContext(Dispatchers.IO) {
                            UpdateChecker.check(BuildConfig.VERSION_NAME)
                        }) {
                            is UpdateChecker.CheckResult.Available ->
                                UpdateBus.available.value = result.update
                            is UpdateChecker.CheckResult.UpToDate ->
                                snackbar.showSnackbar("Sei gia' aggiornato (v${'$'}{result.current})")
                            is UpdateChecker.CheckResult.Failed ->
                                snackbar.showSnackbar("Controllo non riuscito: ${'$'}{result.reason}")
                        }
                    }
                }) { Text("Controlla aggiornamenti") }
            }

            SettingsCard("Dati") {
                Text(
                    "Elimina cronologia, archivio locale e sessione Instagram.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { showClearDialog = true }) { Text("Cancella tutti i dati") }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showLogin) {
        LoginDialog(
            onDismiss = { showLogin = false },
            onLogin = { user, pass, code, onResult -> viewModel.login(user, pass, code, onResult) }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Cancellare tutti i dati?") },
            text = { Text("Verranno eliminati cronologia, archivio locale e sessione Instagram. Azione irreversibile.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    viewModel.logout()
                    viewModel.clearAllData()
                }) { Text("Cancella tutto") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Annulla") }
            }
        )
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun LoginDialog(
    onDismiss: () -> Unit,
    onLogin: (String, String, String?, (Boolean, String) -> Unit) -> Unit
) {
    var user by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var twoFactor by rememberSaveable { mutableStateOf("") }
    var needsTwoFactor by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Accedi a Instagram") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    label = { Text("Nome utente o email") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                if (needsTwoFactor) {
                    OutlinedTextField(
                        value = twoFactor,
                        onValueChange = { twoFactor = it },
                        label = { Text("Codice 2FA") },
                        singleLine = true
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onLogin(user, password, twoFactor.takeIf { it.isNotBlank() }) { ok, result ->
                        if (ok) onDismiss()
                        else if (result == "2fa") {
                            needsTwoFactor = true
                            error = "Inserisci il codice di verifica a due fattori"
                        } else {
                            error = "Credenziali non valide o errore di rete, riprova"
                        }
                    }
                },
                enabled = user.isNotBlank() && password.isNotBlank() &&
                    (!needsTwoFactor || twoFactor.isNotBlank())
            ) { Text("Accedi") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annulla") }
        }
    )
}
