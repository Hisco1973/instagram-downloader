package com.socialgrab.app.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.update.UpdateBus
import com.socialgrab.app.update.UpdateChecker
import com.socialgrab.app.upscale.UpscaleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import com.socialgrab.app.ui.theme.ThemeMode
import kotlinx.coroutines.flow.collectLatest
import java.io.File

@Composable
fun SettingsScreen(
    onThemeChanged: (ThemeMode) -> Unit,
    onOpenLogin: () -> Unit
) {
    val viewModel: SettingsViewModel = viewModel { SettingsViewModel() }
    val loggedIn by viewModel.loggedIn.collectAsState()
    val username by viewModel.username.collectAsState()
    // v1.1.71 (richiesta di Ale): stato del controllo sessione
    val igCheck by viewModel.igSessionCheck.collectAsState()
    val threadsCheck by viewModel.threadsSessionCheck.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    var showClearDialog by remember { mutableStateOf(false) }

    val themeMode by viewModel.themeMode.collectAsState()

    LaunchedEffect(Unit) {
        onThemeChanged(themeMode)
        viewModel.events.collectLatest { snackbar.showSnackbar(it) }
    }
    LaunchedEffect(themeMode) { onThemeChanged(themeMode) }

    // FIX v1.1.15: il login ora avviene in un'Activity separata: quando si
    // torna qui (ON_RESUME) lo stato di login va riletto, altrimenti resta
    // "Non connesso" finche' non si riapre l'app
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshLogin()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // v1.1.71 (richiesta di Ale): controllo VERO della
                        // sessione lato server, PRIMA del pulsante Disconnetti
                        TextButton(
                            onClick = { viewModel.checkIgSession() },
                            enabled = igCheck !is SettingsViewModel.SessionCheckUi.Checking
                        ) { Text("Controlla sessione") }
                        // v1.1.72 (richiesta di Ale): apre la home di
                        // Instagram nel browser dell'app coi cookie di
                        // sessione: il feed = loggato, la pagina di login =
                        // sloggato, con i SUOI occhi
                        val ctx = LocalContext.current
                        TextButton(onClick = {
                            ctx.startActivity(
                                Intent(ctx, SessionViewActivity::class.java)
                                    .putExtra(SessionViewActivity.EXTRA_URL, "https://www.instagram.com/")
                                    .putExtra(SessionViewActivity.EXTRA_COOKIES, com.socialgrab.app.net.InstagramSession.get(ctx).rawCookies() ?: "")
                                    .putExtra(SessionViewActivity.EXTRA_COOKIE_HOST, "instagram.com")
                            )
                        }) { Text("Apri pagina") }
                        TextButton(onClick = { viewModel.logout() }) { Text("Disconnetti") }
                    }
                } else {
                    Text(
                        "Non connesso. Accedi per scaricare storie e contenuti privati a cui hai accesso.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = onOpenLogin) { Text("Accedi (pagina Instagram)") }
                }
            }

            ThreadsAccountCard(viewModel)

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

            // v1.2.0 (richiesta di Ale): quadratino della compatibilita' 4K
            // v1.2.14 (richiesta di Ale, 01/01/2027): dentro SOLO i due
            // modelli col loro dettaglio tecnico, i limiti e le info
            // telefono. Via la telecronaca (catena, dialog, dove finisce la
            // foto, ripasso, confronto e onda)
            SettingsCard("Rendi 4K: i modelli") {
                val ctx4k = LocalContext.current
                // FIX v1.2.2: check su thread in background (mai sulla UI)
                var rep4k by remember { mutableStateOf<UpscaleEngine.CompatReport?>(null) }
                LaunchedEffect(Unit) {
                    rep4k = withContext(Dispatchers.Default) { UpscaleEngine.compat(ctx4k) }
                }
                Text(
                    "Il pulsante \"Rendi 4K\" nel viewer elabora le foto col motore ncnn, tutto su GPU (Vulkan), zero download: i modelli sono DENTRO l'app.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text("I due modelli", style = MaterialTheme.typography.titleSmall)
                // v1.2.23 (richiesta di Ale, URLATA: "VOGLIO I DETTAGLI
                // DEI MODELLI"): dimensioni REALI lette dai file installati
                val upFile = File(ctx4k.filesDir, "models/4k/ultrasharp-4x.bin")
                val upModelMb = if (upFile.exists()) "%.0f MB".format(upFile.length() / 1048576.0) else "nel pacchetto"
                val debFile = File(ctx4k.filesDir, "models/deblur/deblur.bin")
                val debModelMb = if (debFile.exists()) "%.0f MB".format(debFile.length() / 1048576.0) else "nel pacchetto"
                Text(
                    "UPSCALE: 4x-UltraSharp (RRDB/ESRGAN, 64 blocchi residuali in densita'). Porta la foto a 4 volte la risoluzione (es. 1080x810 diventa 4320x3240), tutto su GPU (Vulkan). Cascata di configurazioni in ordine: fp32 tile 128 -> fp32 tile 64 -> fp16 tile 128 -> fp16 tile 64 -> ibrida (memoria fp16, aritmetica fp32): vince la PRIMA che gira sul telefono e il suo nome appare sotto la percentuale mentre elabora.\n" +
                        "DEBLUR: NAFNet-GoPro-width64 (megvii-research, ECCV 2022, pesi ufficiali del dataset GoPro), convertito in formato ncnn dalla CI a ogni build. Toglie la sfocatura dalla foto PRIMA dell'upscale, gira su GPU in fp32 a tile da 256 px con prepad 64, e il COLORE finale e' garantito uguale all'originale (croma dell'origine + luminanza del deblur).\n" +
                        "Dimensioni reali dei modelli installati: upscale " + upModelMb + ", deblur " + debModelMb + ". Tutti e due dentro l'APK: il 4K funziona anche senza internet. A ogni aggiornamento si ricaricano freschi dal pacchetto nuovo.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text("Limiti", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Foto fino a 4 MP per il 4K. Termoguardia: se il telefono supera i 43 gradi il 4K si ferma da solo per non cuocersi.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                rep4k?.let { rep ->
                    Text(
                        "Telefono: ${rep.model}" + (if (rep.soc.isNotBlank()) " (chip: ${rep.soc})" else ""),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "RAM: ${"%.1f".format(rep.ramGb)} GB · Vulkan: ${if (rep.vulkan) "sì" else "no"} · CPU 64 bit: ${if (rep.arm64) "sì" else "no"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        if (rep.compatible) {
                            "Il tuo telefono È compatibile: il pulsante \"Rendi 4K\" compare nel viewer delle foto."
                        } else {
                            "Il tuo telefono NON è compatibile: ${rep.reasons.joinToString("; ")}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (rep.compatible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }

            SettingsCard("Cartelle di destinazione") {
                Text(
                    "Foto in Immagini/SocialGrab · Video in Video/SocialGrab · Log e crash in Download/SocialGrab (solo file di testo, mai i media: niente doppioni in galleria). Le cartelle sono create automaticamente al salvataggio.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // FIX v1.1.24 (richiesta di Ale): lista delle cartelle che
                // l'app usa davvero, ognuna con un pulsante che la apre
                // nell'app File NATIVA di Android (com.android.documentsui),
                // non nell'archivio di Samsung
                val ctx = LocalContext.current
                val folderScope = rememberCoroutineScope()
                listOf(
                    Triple("Foto in Galleria", Environment.DIRECTORY_PICTURES, "SocialGrab"),
                    Triple("Video in Galleria", Environment.DIRECTORY_MOVIES, "SocialGrab"),
                    Triple("Log e crash", Environment.DIRECTORY_DOWNLOADS, "SocialGrab")
                ).forEach { (label, envDir, sub) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "$envDir/$sub",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = {
                            openFolderInFileManager(ctx, envDir, sub) { msg ->
                                folderScope.launch { snackbar.showSnackbar(msg) }
                            }
                        }) {
                            Icon(Icons.Filled.FolderOpen, null, Modifier.size(16.dp))
                            Text(" Apri")
                        }
                    }
                }
            }

            // FIX v1.1.32: cobalt rimosso (mai funzionato: API a chiave e
            // istanze irraggiungibili). Al suo posto, quando l'estrazione
            // nativa fallisce, l'app prova in automatico i siti di download
            // (storysaver, snapgram, saveclip): nessuna configurazione.
            SettingsCard("Siti di download (fallback)") {
                Text(
                    "Se l'estrazione nativa non trova i media, l'app prova in automatico i siti di download " +
                        "(storysaver.net, snapgram.io, saveclip.app e i downloader Threads) come ultima spiaggia. " +
                        "Nessuna configurazione: il metodo usato (e quelli falliti) si vede nel dettaglio di ogni post in Cronologia.",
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
                // v1.1.25: Ale vuole scegliere se esportare solo la sessione
                // corrente (log corto) o il log completo (richiesta di Ale)
                var showLogDialog by remember { mutableStateOf(false) }
                // v1.2.2 (richiesta di Ale): conferma prima di svuotare il log
                var showClearLogDialog by remember { mutableStateOf(false) }
                val exportLog: (Boolean) -> Unit = { sessionOnly ->
                    scope2.launch {
                        val ok = withContext(Dispatchers.IO) {
                            AppLogger.exportToDownloads(SocialGrabApp.get(), sessionOnly)
                        }
                        snackbar.showSnackbar(
                            if (ok) {
                                if (sessionOnly) "Log della sessione esportato in Download/"
                                else "Log completo esportato in Download/"
                            } else "Log vuoto o esportazione non riuscita"
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showLogDialog = true }) { Text("Esporta log (.txt)") }
                    TextButton(onClick = { showClearLogDialog = true }) { Text("Svuota log") }
                }
                if (showLogDialog) {
                    AlertDialog(
                        onDismissRequest = { showLogDialog = false },
                        title = { Text("Quale log vuoi esportare?") },
                        text = {
                            Text(
                                "Sessione corrente: solo da quando hai aperto l'app (file corto).\n\nCompleto: tutta la giornata e i giorni precedenti (file lungo)."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showLogDialog = false
                                exportLog(true)
                            }) { Text("Sessione corrente") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showLogDialog = false
                                exportLog(false)
                            }) { Text("Completo") }
                        }
                    )
                }
                if (showClearLogDialog) {
                    AlertDialog(
                        onDismissRequest = { showClearLogDialog = false },
                        title = { Text("Svuotare il log?") },
                        text = {
                            Text("Il log diagnostico viene cancellato per sempre. Se ti serve un log da inviare, esportalo prima con il pulsante qui sopra.")
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showClearLogDialog = false
                                scope2.launch {
                                    withContext(Dispatchers.IO) { AppLogger.clear(SocialGrabApp.get()) }
                                    snackbar.showSnackbar("Log svuotato")
                                }
                            }) { Text("Svuota") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showClearLogDialog = false }) { Text("Annulla") }
                        }
                    )
                }
            }

            SettingsCard("Aggiornamenti") {
                Text(
                    "Versione installata: ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE}). L'app controlla automaticamente le nuove versioni all'avvio; da qui puoi forzare la verifica.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // FIX v1.2.4 (bug di Ale): il check non puo' partire nello
                // scope di questa pagina, che viene smontata appena cambi tab:
                // la coroutine moriva a meta' e il dialog non usciva piu'.
                // Ora il check vive in UpdateBus e sopravvive al cambio tab
                val upScope = rememberCoroutineScope()
                TextButton(onClick = {
                    UpdateBus.checkNow(BuildConfig.VERSION_NAME) { result ->
                        when (result) {
                            is UpdateChecker.CheckResult.UpToDate ->
                                upScope.launch { snackbar.showSnackbar("Sei gia' aggiornato (v${result.current}, versionCode ${BuildConfig.VERSION_CODE})") }
                            is UpdateChecker.CheckResult.Failed ->
                                upScope.launch { snackbar.showSnackbar("Controllo non riuscito: ${result.reason}") }
                            else -> {}
                        }
                    }
                }) { Text("Controlla aggiornamenti") }
            }

            BackupSection(viewModel)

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

    // v1.1.71 (richiesta di Ale): risultato del controllo sessione Instagram
    igCheck?.let { state ->
        AlertDialog(
            onDismissRequest = {
                if (state !is SettingsViewModel.SessionCheckUi.Checking) viewModel.dismissIgSessionCheck()
            },
            title = {
                Text(
                    if (state is SettingsViewModel.SessionCheckUi.Checking) "Controllo sessione Instagram"
                    else when ((state as SettingsViewModel.SessionCheckUi.Done).alive) {
                        true -> "Sessione Instagram OK"
                        false -> "Sessione Instagram scaduta"
                        null -> "Controllo sessione Instagram"
                    }
                )
            },
            text = {
                Text(
                    if (state is SettingsViewModel.SessionCheckUi.Checking)
                        "Sto chiedendo a Instagram se i cookie valgono ancora..."
                    else (state as SettingsViewModel.SessionCheckUi.Done).message
                )
            },
            confirmButton = {
                if (state is SettingsViewModel.SessionCheckUi.Done) {
                    if (state.alive == false) {
                        TextButton(onClick = {
                            viewModel.dismissIgSessionCheck()
                            onOpenLogin()
                        }) { Text("Rifai il login") }
                    } else {
                        TextButton(onClick = { viewModel.dismissIgSessionCheck() }) { Text("Ok") }
                    }
                }
            },
            dismissButton = {
                if (state is SettingsViewModel.SessionCheckUi.Done) {
                    TextButton(onClick = { viewModel.dismissIgSessionCheck() }) { Text("Chiudi") }
                }
            }
        )
    }

    // v1.1.71: risultato del controllo sessione Threads
    threadsCheck?.let { state ->
        val ctx2 = LocalContext.current
        AlertDialog(
            onDismissRequest = {
                if (state !is SettingsViewModel.SessionCheckUi.Checking) viewModel.dismissThreadsSessionCheck()
            },
            title = {
                Text(
                    if (state is SettingsViewModel.SessionCheckUi.Checking) "Controllo sessione Threads"
                    else when ((state as SettingsViewModel.SessionCheckUi.Done).alive) {
                        true -> "Sessione Threads OK"
                        false -> "Sessione Threads scaduta"
                        null -> "Controllo sessione Threads"
                    }
                )
            },
            text = {
                Text(
                    if (state is SettingsViewModel.SessionCheckUi.Checking)
                        "Sto chiedendo a Threads se i cookie valgono ancora..."
                    else (state as SettingsViewModel.SessionCheckUi.Done).message
                )
            },
            confirmButton = {
                if (state is SettingsViewModel.SessionCheckUi.Done) {
                    if (state.alive == false) {
                        TextButton(onClick = {
                            viewModel.dismissThreadsSessionCheck()
                            ctx2.startActivity(Intent(ctx2, ThreadsLoginActivity::class.java))
                        }) { Text("Rifai il login") }
                    } else {
                        TextButton(onClick = { viewModel.dismissThreadsSessionCheck() }) { Text("Ok") }
                    }
                }
            },
            dismissButton = {
                if (state is SettingsViewModel.SessionCheckUi.Done) {
                    TextButton(onClick = { viewModel.dismissThreadsSessionCheck() }) { Text("Chiudi") }
                }
            }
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
fun SettingsCard(title: String, content: @Composable () -> Unit) {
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

/**
 * FIX v1.1.24 (richiesta di Ale): apre una cartella dell'app nell'app File
 * NATIVA di Android (DocumentsUI, com.android.documentsui), non nell'archivio
 * di Samsung. Cascata di tentativi: (1) app File nativa esplicita, (2) qualunque
 * app che sa aprire le cartelle, (3) chooser; se non esiste niente, avvisa con
 * la snackbar. Se la cartella non e' ancora stata creata (prima del primo
 * salvataggio) lo dice invece di aprire una cartella inesistente.
 */
private fun openFolderInFileManager(
    context: Context,
    envDir: String,
    sub: String,
    onMessage: (String) -> Unit
) {
    @Suppress("DEPRECATION")
    val dir = File(Environment.getExternalStoragePublicDirectory(envDir), sub)
    if (!dir.exists()) {
        onMessage("Cartella non ancora creata: appare dopo il primo salvataggio")
        return
    }
    val docId = "primary:$envDir/$sub"
    val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    // 1) app File nativa di Android (DocumentsUI)
    val native = Intent(view).setPackage("com.android.documentsui")
    if (runCatching { context.startActivity(native) }.isSuccess) return
    // 2) qualunque file manager installato sa aprire le cartelle
    if (runCatching { context.startActivity(view) }.isSuccess) return
    // 3) chooser esplicito
    val chooser = Intent.createChooser(view, "Apri cartella")
    if (runCatching { context.startActivity(chooser) }.isSuccess) return
    onMessage("Nessuna app per aprire le cartelle trovata sul telefono")
}
