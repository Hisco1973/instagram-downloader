package com.socialgrab.app

import android.content.Intent
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.update.UpdateBus
import com.socialgrab.app.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import com.socialgrab.app.extract.LinkParser
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.ui.history.HistoryScreen
import com.socialgrab.app.ui.home.HomeScreen
import com.socialgrab.app.ui.home.HomeViewModel
import com.socialgrab.app.ui.categories.CategoriesScreen
import com.socialgrab.app.ui.home.SharedLinkBus
import com.socialgrab.app.ui.settings.InstagramLoginActivity
import com.socialgrab.app.ui.settings.SettingsScreen
import com.socialgrab.app.ui.theme.SocialGrabTheme
import com.socialgrab.app.ui.theme.ThemeMode
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent, savedInstanceState)
        val themePref = getSharedPreferences("settings", MODE_PRIVATE)
            .getString("theme", ThemeMode.SCURO.name)
        val startTheme = runCatching { ThemeMode.valueOf(themePref ?: "") }.getOrDefault(ThemeMode.SCURO)
        setContent {
            var themeMode by rememberSaveable { mutableStateOf(startTheme) }
            SocialGrabTheme(themeMode) {
                SocialGrabApp(
                    onThemeChanged = { themeMode = it }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent, null)
    }

    private fun handleIntent(intent: Intent?, savedInstanceState: Bundle?) {
        intent ?: return
        // v1.1.62 (richiesta di Ale): tap su una notifica di download =
        // app aperta in Home col focus sul post di quella notifica
        val focusId = intent.getLongExtra("focus_record_id", -1L)
        if (focusId > 0) {
            com.socialgrab.app.ui.home.ContentFocusBus.requestRecordFocus(focusId)
        }
        // v1.2.0 FIX "dialog zombie" (report .74 di Ale): se Android uccide il
        // processo in background e l app viene riaperta, il sistema RILANCIA
        // l activity con l intent ORIGINALE: il link condiviso tempo prima
        // veniva ri-processato e il dialog risorgeva ogni volta. Due barriere:
        // (1) rilancio con stato salvato = NON e una condivisione fresca;
        // (2) impronta del link gia gestito negli ultimi 3 giorni (prefs).
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_VIEW) {
            if (savedInstanceState != null) {
                return
            }
            val prefs = getSharedPreferences("share_dedup", MODE_PRIVATE)
            val testo = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.dataString ?: ""
            val impronta = (intent.action ?: "") + "|" + testo
            val adesso = System.currentTimeMillis()
            if (prefs.getString("fp", "") == impronta &&
                adesso - prefs.getLong("ts", 0L) < 3L * 24 * 3600 * 1000
            ) {
                return
            }
            prefs.edit().putString("fp", impronta).putLong("ts", adesso).apply()
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                LinkParser.firstUrlIn(text)?.let { SharedLinkBus.incoming.value = it }
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                SharedLinkBus.incoming.value = uri.toString()
            }
        }
    }
}

data class TabItem(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SocialGrabApp(onThemeChanged: (ThemeMode) -> Unit) {
    val incomingLink by SharedLinkBus.incoming.collectAsState()
    val updateAvailable by UpdateBus.available.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // v1.2.3 (richiesta di Ale): il download dell'aggiornamento vive nel
    // UpdateService: qui si legge solo lo stato per la barra in alto
    val updateDownload by UpdateBus.download.collectAsState()
    // FIX v1.1.15: il login Instagram ora vive in una Activity dedicata
    // (InstagramLoginActivity). Prima era un overlay Compose con la WebView
    // in AndroidView + layer software: la pagina si vedeva ma i tocchi non
    // arrivavano. In Activity pura il touch funziona sempre.

    // v1.1.50 (richiesta di Ale): la Cronologia NON e' piu' una tab: si apre
    // a SCHERMO INTERO dal bottone "Cronologia" della Home (e dal tap su un
    // post, e dalle categorie). La barra sotto resta a 3 tab.
    val tabs = remember {
        listOf(
            TabItem("home", "Home", Icons.Filled.Download),
            TabItem("categorie", "Categorie", Icons.Filled.Folder),
            TabItem("impostazioni", "Impostazioni", Icons.Filled.Settings)
        )
    }
    val pagerState = rememberPagerState(pageCount = { tabs.size })
    var showHistory by remember { mutableStateOf(false) }

    // v1.1.74 (richiesta di Ale): "se sto nelle impostazioni o categorie o
    // cronologia o qualsiasi altro e vado indietro, l'app deve tornare nella
    // home, se poi dalla home ripeto indietro allora si chiude, se invece
    // sono gia' nella home la prima volta che faccio indietro esce l'avviso
    // premi un'altra volta per chiudere". Questo BackHandler globale e'
    // composto PRIMA di quelli interni (Cronologia, selezione multipla,
    // dialog): cosi' quando c'e' un handler piu' specifico vince lui,
    // altrimenti vince questo.
    var lastBackPress by remember { mutableStateOf(0L) }
    androidx.activity.compose.BackHandler {
        if (pagerState.currentPage != 0) {
            scope.launch { pagerState.animateScrollToPage(0) }
        } else {
            val adesso = System.currentTimeMillis()
            if (adesso - lastBackPress < 2000) {
                (context as? android.app.Activity)?.finish()
            } else {
                lastBackPress = adesso
                android.widget.Toast.makeText(
                    context,
                    "Premi un'altra volta indietro per chiudere",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // FIX v1.1.45 (richiesta di Ale): tap su un post della Home → dettaglio
    // dello stesso post in Cronologia: qui si scrolla sulla tab giusta, il
    // dettaglio lo apre HistoryScreen ascoltando il bus
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.socialgrab.app.ui.home.ContentFocusBus.open.collect { c ->
            if (c != null) showHistory = true
        }
    }
    // v1.1.73 (richiesta di Ale: "quando clicco sulla notifica deve aprirsi
    // l'app SEMPRE"): il tap su una notifica chiude la Cronologia se aperta
    // e torna alla tab Home; poi HomeScreen scrolla e evidenzia il post
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.socialgrab.app.ui.home.ContentFocusBus.goHome.collect { rid ->
            if (rid != null) {
                showHistory = false
                scope.launch { pagerState.scrollToPage(0) }
                com.socialgrab.app.ui.home.ContentFocusBus.consumedGoHome()
            }
        }
    }
    // v1.1.18: filtro categoria condiviso tra la sezione Categorie e la
    // Cronologia: tocchi una categoria -> Cronologia filtrata su quella
    val categoryFilter = remember { mutableStateOf<String?>(null) }

    // ================ v1.1.74: DIALOG DEL PROFILO OVUNQUE ================
    // (richiesta di Ale: "se l'app e' aperta ovunque sono mi esce sta dialogo
    // da vedere, ma se sta in background mi fa uscire una notifica che se
    // clicco apro l'app e mi esce sta dialogo")
    // La stessa istanza del ViewModel della Home (stesso owner activity):
    // il Si' del dialog parte con la stessa logica di sempre.
    val homeViewModel: HomeViewModel = androidx.lifecycle.viewmodel.compose.viewModel { HomeViewModel() }
    // l'app e' in primo piano? (per decidere se mostrare il dialog o la
    // notifica quando la scansione finisce)
    var appInPrimoPiano by remember { mutableStateOf(true) }
    val lifecycleOwnerMain = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwnerMain) {
        val osservatore = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> appInPrimoPiano = true
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> appInPrimoPiano = false
                else -> {}
            }
        }
        lifecycleOwnerMain.lifecycle.addObserver(osservatore)
        onDispose { lifecycleOwnerMain.lifecycle.removeObserver(osservatore) }
    }
    // se la scansione finisce mentre l'app e' in BACKGROUND: notifica "ho
    // letto il profilo", il tap apre l'app e il dialog e' gia' li' (il bus
    // e' uno StateFlow, il valore non si perde)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.socialgrab.app.ui.home.ContentFocusBus.profileAsk.collect { ask ->
            if (ask != null && !appInPrimoPiano) {
                runCatching {
                    val notifica = androidx.core.app.NotificationCompat.Builder(
                        context, SocialGrabApp.CHANNEL_DOWNLOADS_DONE
                    )
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("Profilo letto")
                        .setContentText(
                            "Trovati " + ask.scan.postUrls.size + " post di @" + ask.scan.username +
                                ": tocca per decidere se scaricare"
                        )
                        .setStyle(
                            androidx.core.app.NotificationCompat.BigTextStyle().bigText(
                                "Trovati " + ask.scan.postUrls.size + " post di @" + ask.scan.username +
                                    (if (ask.scan.totalPosts > ask.scan.postUrls.size)
                                        " (il profilo ne dichiara " + ask.scan.totalPosts + ")" else "") +
                                    ": tocca per decidere se scaricare"
                            )
                        )
                        .setAutoCancel(true)
                        .setContentIntent(
                            android.app.PendingIntent.getActivity(
                                context, 0,
                                android.content.Intent(context, MainActivity::class.java),
                                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                        .build()
                    val manager = context.getSystemService(android.content.Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager
                    manager.notify(777001, notifica)
                }
            }
        }
    }
    // il dialog VERO: composto qui in MainActivity, quindi sta sopra OGNI
    // schermata (Home, Categorie, Impostazioni, Cronologia aperta)
    val profileAsk by com.socialgrab.app.ui.home.ContentFocusBus.profileAsk.collectAsState()
    profileAsk?.let { ask ->
        val sc = ask.scan
        AlertDialog(
            onDismissRequest = { com.socialgrab.app.ui.home.ContentFocusBus.consumedProfileAsk() },
            // v1.2.21: se arriva con recordId il dialog nasce da
            // Riprova/Controlla aggiornamenti su un riquadro che c'e' GIA'
            title = {
                Text(
                    if (ask.recordId != null) "Aggiornare il profilo @${sc.username}?"
                    else "Scaricare il profilo @${sc.username}?"
                )
            },
            text = {
                Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
                    Text("Trovati nel profilo:", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Post: " + sc.postUrls.size +
                            (if (sc.totalPosts > sc.postUrls.size) " (il profilo ne dichiara " + sc.totalPosts + ": li leggo TUTTI durante il download)" else ""),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Storie: " + if (sc.storyCount >= 0) sc.storyCount.toString() else "serve il login",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Evidenze: " + sc.highlights.size +
                            (if (sc.highlights.isNotEmpty()) " (" + sc.highlights.sumOf { it.mediaCount } + " item)" else ""),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Foto profilo: " + if (sc.profilePicUrl != null) "si" else "no",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Tutto in UN riquadro solo, diviso in sezioni (Post, Storie, Evidenze, Profilo).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (ask.recordId != null) {
                        Text(
                            "Riquadro gia' in archivio: l'aggiornamento scarica SOLO i file nuovi nello stesso riquadro.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    sc.notes.forEach { nota ->
                        Text(
                            nota,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    com.socialgrab.app.ui.home.ContentFocusBus.consumedProfileAsk()
                    if (ask.recordId != null) {
                        homeViewModel.confirmProfileRetry(ask.recordId, ask.url)
                    } else {
                        homeViewModel.confirmProfileDownload(ask.url)
                    }
                }) { Text(if (ask.recordId != null) "Si', aggiorna" else "Si', scarica tutto") }
            },
            dismissButton = {
                TextButton(onClick = { com.socialgrab.app.ui.home.ContentFocusBus.consumedProfileAsk() }) { Text("No") }
            }
        )
    }

    // v1.2.3 (richiesta di Ale): la barra del download dell'aggiornamento sta
    // SOPRA A TUTTO (Box esterno): mentre scarica l'app resta usabile
    Box(Modifier.fillMaxSize()) {
        if (showHistory) {
            // v1.1.50: la Cronologia a schermo intero; il tasto indietro la chiude
            // v1.1.74 (richiesta di Ale): da qualunque schermata il tasto indietro
            // riporta SEMPRE alla Home, anche chiudendo la Cronologia
            androidx.activity.compose.BackHandler {
                showHistory = false
                scope.launch { pagerState.scrollToPage(0) }
            }
            HistoryScreen(
                categoryFilter = categoryFilter.value,
                onClearCategoryFilter = { categoryFilter.value = null },
                // v1.1.60: swipe da sinistra a destra = chiude la Cronologia
                onClose = { showHistory = false }
            )
        } else {
            Scaffold(
                bottomBar = {
                    NavigationBar {
                        tabs.forEachIndexed { index, tab ->
                            NavigationBarItem(
                                selected = pagerState.currentPage == index,
                                onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                                icon = { Icon(tab.icon, contentDescription = tab.label) },
                                label = { Text(tab.label) }
                            )
                        }
                    }
                }
            ) { padding ->
                HorizontalPager(
                    state = pagerState,
                    // v1.2.6 (richiesta di Ale): lo swipe sulle foto della
                    // Home, a fine corsa, NON deve piu' cambiare tab: le tab
                    // si cambiano SOLO toccandole nella barra qui sopra
                    userScrollEnabled = false,
                    modifier = Modifier.padding(padding)
                ) { page ->
                    when (page) {
                        0 -> HomeScreen(onOpenHistory = { showHistory = true })
                        1 -> CategoriesScreen(
                            onOpenCategory = { cat ->
                                categoryFilter.value = cat
                                showHistory = true
                            }
                        )
                        else -> SettingsScreen(
                            onThemeChanged = onThemeChanged,
                            onOpenLogin = {
                                context.startActivity(
                                    android.content.Intent(context, InstagramLoginActivity::class.java)
                                )
                            }
                        )
                    }
                }
            }
        }
        // v1.2.3: barra NON bloccante del download aggiornamento (il download
        // vero gira nel UpdateService: sopravvive anche in background)
        updateDownload?.let { download ->
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            // v1.2.26 (richiesta di Ale): "10% di 300 MB",
                            // percentuale + MB totali e MB scaricati
                            if (download.totalBytes > 0L)
                                "Aggiornamento in download... ${download.progress}% di ${download.totalBytes / 1048576L} MB (${download.doneBytes / 1048576L} MB scaricati)"
                            else
                                "Aggiornamento in download... ${download.progress}%",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        LinearProgressIndicator(
                            progress = { download.progress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                        )
                    }
                    IconButton(onClick = {
                        com.socialgrab.app.update.UpdateService.stop(context)
                    }) {
                        Icon(Icons.Filled.Close, contentDescription = "Annulla aggiornamento")
                    }
                }
            }
        }
    }

    // v1.1.71 (richiesta di Ale): a ogni apertura, PRIMA del controllo
    // aggiornamenti, controllo VERO delle sessioni Instagram e Threads: se
    // il server rifiuta i cookie (sessione scaduta o invalidata da Meta),
    // dialog che propone il login e al Si' apre la WebView giusta.
    val reloginQueue = remember { androidx.compose.runtime.mutableStateListOf<String>() }

    // v1.1.73 (richiesta di Ale): i post VECCHI col nome account mancante
    // ("Instagram"/"Threads" al posto del nome giusto) si riparano da soli
    // una volta sola, in secondo piano: un post alla volta, con pace tra le
    // richieste. I file non si toccano, si aggiunge solo il nome.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        if (!prefs.getBoolean("author_backfill_done", false)) {
            prefs.edit().putBoolean("author_backfill_done", true).apply()
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { com.socialgrab.app.extract.AuthorRecovery.backfill(context) }
                    .onFailure {
                        com.socialgrab.app.core.AppLogger.log(
                            "APP",
                            "Riparazione nomi non riuscita: " + (it.message ?: "?")
                        )
                    }
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        val app = com.socialgrab.app.SocialGrabApp.get()
        val igSession = InstagramSession.get(app)
        if (igSession.isLoggedIn()) {
            val ig = runCatching { igSession.checkAlive() }.getOrNull()
            if (ig is com.socialgrab.app.net.SessionCheck.Dead) reloginQueue.add("instagram")
        }
        val thSession = com.socialgrab.app.net.ThreadsSession.get(app)
        if (thSession.isLoggedIn()) {
            val th = runCatching { thSession.checkAlive() }.getOrNull()
            if (th is com.socialgrab.app.net.SessionCheck.Dead) reloginQueue.add("threads")
        }
        val result = withContext(Dispatchers.IO) { UpdateChecker.check(BuildConfig.VERSION_NAME) }
        if (result is UpdateChecker.CheckResult.Available) {
            UpdateBus.available.value = result.update
        }
    }

    reloginQueue.firstOrNull()?.let { target ->
        val targetIsIg = target == "instagram"
        AlertDialog(
            onDismissRequest = { reloginQueue.remove(target) },
            title = { Text(if (targetIsIg) "Instagram si e' disconnesso" else "Threads si e' disconnesso") },
            text = {
                Text(
                    (if (targetIsIg) "La sessione di Instagram" else "La sessione di Threads") +
                        " non vale piu' per il server (Meta la fa scadere o la invalida). Rifare il login adesso?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    reloginQueue.remove(target)
                    context.startActivity(
                        android.content.Intent(
                            context,
                            if (targetIsIg) InstagramLoginActivity::class.java
                            else com.socialgrab.app.ui.settings.ThreadsLoginActivity::class.java
                        )
                    )
                }) { Text("Si', rifai il login") }
            },
            dismissButton = {
                TextButton(onClick = { reloginQueue.remove(target) }) { Text("Più tardi") }
            }
        )
    }

    updateAvailable?.takeIf { reloginQueue.isEmpty() }?.let { update ->
        AlertDialog(
            onDismissRequest = { UpdateBus.available.value = null },
            title = { Text("Nuova versione ${update.version}") },
            text = {
                Text(
                    // v1.1.70 (richiesta di Ale): sopra il pulsante Aggiorna
                    // si vedono ENTRAMBE le versioni, nome e versionCode
                    "E' disponibile la versione ${update.version}" +
                        (if (update.remoteCode != null) " (versionCode ${update.remoteCode})" else "") +
                        " (hai la ${update.current}, versionCode ${BuildConfig.VERSION_CODE}).\n" +
                        "Il download va avanti anche in background: mentre scarica puoi continuare a usare l'app, compare solo una barra in alto."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    UpdateBus.available.value = null
                    com.socialgrab.app.update.UpdateService.start(context, update.apkUrl)
                }) { Text("Aggiorna") }
            },
            dismissButton = {
                TextButton(onClick = { UpdateBus.available.value = null }) { Text("Più tardi") }
            }
        )
    }

    // v1.1.41 (richiesta di Ale): "se condivido un link deve controllare se
    // l'ho gia' scaricato prima, anche se l'ho messo 3 mesi prima" + focus
    // sul nuovo post da qualsiasi schermata dell'app.
    var duplicateShare by remember { mutableStateOf<com.socialgrab.app.data.ContentEntity?>(null) }
    var pendingShareUrl by remember { mutableStateOf("") }
    var pendingSharePlatform by remember { mutableStateOf(com.socialgrab.app.data.Platform.INSTAGRAM) }
    var pendingShareType by remember { mutableStateOf(com.socialgrab.app.data.ContentType.UNKNOWN) }
    val startSharedDownload = { u: String, p: com.socialgrab.app.data.Platform, t: com.socialgrab.app.data.ContentType ->
        scope.launch(Dispatchers.IO) {
            val app = com.socialgrab.app.SocialGrabApp.get()
            val id = app.repository.createQueued(u, p, t)
            com.socialgrab.app.work.DownloadScheduler.enqueue(app, id, u)
        }
        // v1.1.41: focus sul nuovo download, da qualsiasi schermata sia partito
        SharedLinkBus.requestFocusOnNewDownload()
        scope.launch {
            pagerState.animateScrollToPage(0)
            android.widget.Toast.makeText(context, "Download avviato", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
        incomingLink?.let { url ->
        // FIX v1.1.21 (richiesta di Ale): il dialog del link condiviso ora
        // ha la TEXTBOX modificabile e DUE azioni: "Scarica" parte subito,
        // "Nella casella" lo mette nel campo della Home come prima.
        var editUrl by remember(url) { mutableStateOf(url) }
        AlertDialog(
            onDismissRequest = { SharedLinkBus.incoming.value = null },
            title = { Text("Link ricevuto") },
            text = {
                Column {
                    Text("Modifica il link se serve, poi scegli cosa fare.")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editUrl,
                        onValueChange = { editUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = LinkParser.firstUrlIn(editUrl) ?: editUrl.trim()
                    SharedLinkBus.incoming.value = null
                    val info = LinkParser.infoFor(clean)
                    if (info == null) {
                        android.widget.Toast.makeText(
                            context, "Link non supportato", android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        // v1.1.41: controllo "gia' scaricato" su TUTTA la
                        // cronologia (anche di mesi fa) prima di partire
                        scope.launch(Dispatchers.IO) {
                            val app = com.socialgrab.app.SocialGrabApp.get()
                            val giaScaricato = app.repository.findAlreadyDownloaded(clean)
                            if (giaScaricato != null) {
                                pendingShareUrl = clean
                                pendingSharePlatform = info.platform
                                pendingShareType = info.contentType
                                duplicateShare = giaScaricato
                            } else {
                                startSharedDownload(clean, info.platform, info.contentType)
                            }
                        }
                    }
                }) { Text("Scarica") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        SharedLinkBus.accepted.value = LinkParser.firstUrlIn(editUrl) ?: editUrl.trim()
                        SharedLinkBus.incoming.value = null
                        // v1.1.41: si va sulla Home cosi' si vede la casella
                        scope.launch { pagerState.animateScrollToPage(0) }
                    }) { Text("Nella casella") }
                    TextButton(onClick = { SharedLinkBus.incoming.value = null }) { Text("Annulla") }
                }
            }
        )
    }

    // v1.1.41 (richiesta di Ale): "gia' scaricato" anche per i link condivisi
    // da altre app: dialog gemello di quello della Home.
    duplicateShare?.let { vecchio ->
        AlertDialog(
            onDismissRequest = { duplicateShare = null },
            title = { Text("Gia' scaricato") },
            text = {
                val quando = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.ITALY)
                    .format(java.util.Date(vecchio.createdAt))
                Text("Hai gia' scaricato questo post il $quando. Vuoi scaricarlo di nuovo?")
            },
            confirmButton = {
                TextButton(onClick = {
                    val u = pendingShareUrl
                    duplicateShare = null
                    if (u.isNotBlank()) startSharedDownload(u, pendingSharePlatform, pendingShareType)
                }) { Text("Scarica comunque") }
            },
            dismissButton = {
                TextButton(onClick = { duplicateShare = null }) { Text("Annulla") }
            }
        )
    }
}
