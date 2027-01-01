package com.socialgrab.app.ui.home

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.socialgrab.app.ui.theme.AccentCyan
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.extract.LinkParser
import com.socialgrab.app.ui.components.AddLinksDialog
import com.socialgrab.app.ui.ManualSiteActivity
import com.socialgrab.app.ui.components.AddLinkLine
import com.socialgrab.app.ui.components.CategoryPickerDialog
import com.socialgrab.app.ui.components.ContentCardActions
import com.socialgrab.app.ui.components.EmptyState
import com.socialgrab.app.ui.components.MediaThumbnails
import com.socialgrab.app.ui.components.MediaViewerDialog
import com.socialgrab.app.ui.components.GradientButton
import com.socialgrab.app.ui.components.PlatformLabel
import com.socialgrab.app.ui.components.StatusBadge
import com.socialgrab.app.ui.components.TypeIcon
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.collectLatest

@Composable
fun HomeScreen(onOpenHistory: () -> Unit) {
    val viewModel: HomeViewModel = viewModel { HomeViewModel() }
    val link by viewModel.link.collectAsState()
    val recent by viewModel.recent.collectAsState()
    // v1.1.50 (richiesta di Ale): categorie + paginazione infinita
    val allCategories by viewModel.categories.collectAsState()
    val visibleCount by viewModel.visibleCount.collectAsState()
    val recentShown = recent.take(visibleCount)
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    var showDeleteDialog by remember { mutableStateOf<ContentEntity?>(null) }
    var showDuplicateDialog by remember { mutableStateOf(false) }
    var selectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<Long>() }
    var showDeleteSelectedDialog by remember { mutableStateOf(false) }
    var viewerPath by remember { mutableStateOf<String?>(null) }
    // v1.1.25: tengo anche il content aperto nel viewer per il pulsante Scarica
    var viewerContent by remember { mutableStateOf<ContentEntity?>(null) }
    // FIX v1.1.26 (richiesta di Ale): il viewer apre la LISTA dei file del post
    // alla posizione giusta, cosi' dentro si scorre col dito tra i file
    var viewerPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var viewerIndex by remember { mutableStateOf(0) }
    var showCategoryFolderDialog by remember { mutableStateOf<ContentEntity?>(null) }
    var showCategoryPicker by remember { mutableStateOf(false) }
    // v1.1.74: il dialog del profilo non vive piu' qui (si perdeva quando la
    // tab Home non era composta): lo mostra MainActivity sopra OGNI
    // schermata, via ContentFocusBus.profileAsk

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    // FIX v1.1.27 (richiesta di Ale: "ODIOSO che la tastiera si apra da sola
    // quando riapro l'app dal background"): quando l'app torna in primo
    // piano (ON_RESUME) si toglie il focus dalla casella del link, cosi'
    // la tastiera NON si riapre da sola. Il focus arriva SOLO se Ale clicca
    // lui sulla casella.
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                focusManager.clearFocus(force = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // FIX v1.1.21 (richiesta di Ale): il tasto indietro / gesto dal bordo con
    // la selezione multipla attiva ANNULLA la selezione invece di uscire
    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selectedIds.clear()
    }

    // v1.1.41: stato del dialog "Gia' scaricato" (dichiarato PRIMA del
    // collector degli eventi, che lo usa nella when)
    var alreadyDownloaded by remember { mutableStateOf<HomeEvent.AlreadyDownloaded?>(null) }

    LaunchedEffect(Unit) {
        viewModel.events.collectLatest { event ->
            when (event) {
                is HomeEvent.Message -> snackbar.showSnackbar(event.text)
                HomeEvent.RequestWritePermission ->
                    permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                is HomeEvent.ConfirmDuplicate -> showDuplicateDialog = true
                is HomeEvent.ConfirmDelete -> showDeleteDialog = event.content
                is HomeEvent.AskCategoryFolder -> showCategoryFolderDialog = event.content
                is HomeEvent.AlreadyDownloaded -> alreadyDownloaded = event
            }
        }
    }

    // v1.1.41 (richiesta di Ale: "quando metto a scaricare qualcosa, in
    // qualsiasi parte dell'app sono, deve focussarsi sul nuovo post cosi'
    // che vedo che e' partito"): alla partenza di un NUOVO download la
    // lista scrolla in cima, dove spunta il post nuovo. Il Riprova NON
    // sposta nulla: se sto guardando un post fallito ci resto.
    val listState = rememberLazyListState()
    val focusTick by SharedLinkBus.focusNewDownload.collectAsState()
    var lastFocusTick by rememberSaveable { mutableStateOf(-1) }
    LaunchedEffect(focusTick) {
        if (focusTick > 0 && lastFocusTick != focusTick) {
            lastFocusTick = focusTick
            val target = minOf(3, maxOf(0, listState.layoutInfo.totalItemsCount - 1))
            listState.animateScrollToItem(target)
        }
    }

    // v1.1.62 (richiesta di Ale): tap su una notifica di download = l'app
    // si apre in Home e la lista scrolla sul post di quella notifica,
    // evidenziato per qualche secondo (bordo come la selezione)
    var highlightId by remember { mutableStateOf<Long?>(null) }
    // v1.1.74 (bug segnalato da Ale: "il post resta evidenziato e non si
    // toglie mai, pure riaprendo l'app o cliccando un'altra notifica"):
    // l'auto-spegnimento del bordo vive in un LaunchedEffect a SE', con chiave
    // highlightId: prima era incatenato allo stesso coroutine dello scroll,
    // che moriva a meta' se lo scroll animato veniva interrotto e cosi' il
    // delay(3000) + highlightId = null non partivano MAI
    LaunchedEffect(highlightId) {
        val acceso = highlightId ?: return@LaunchedEffect
        kotlinx.coroutines.delay(3000)
        if (highlightId == acceso) highlightId = null
    }
    LaunchedEffect(Unit) {
        com.socialgrab.app.ui.home.ContentFocusBus.pendingRecordId.collect { rid ->
            if (rid != null) {
                // v1.1.73 (richiesta di Ale: "quando clicco sulla notifica a
                // volte non si apre la home col post evidenziato"): il record
                // puo' non essere ancora nella lista (database ancora in
                // caricamento): si ASPETTA fino a 8 secondi invece di buttare
                // l'evento al primo tentativo fallito
                var idx = viewModel.recent.value.indexOfFirst { it.id == rid }
                if (idx < 0) {
                    val scadenza = System.currentTimeMillis() + 8000
                    while (idx < 0 && System.currentTimeMillis() < scadenza) {
                        kotlinx.coroutines.delay(150)
                        idx = viewModel.recent.value.indexOfFirst { it.id == rid }
                    }
                }
                if (idx >= 0) {
                    while (visibleCount <= idx) viewModel.loadMore()
                    // v1.1.73: si aspetta anche che la lista abbia DAVVERO
                    // composto il post, altrimenti lo scroll parte a vuoto
                    val scadenza2 = System.currentTimeMillis() + 3000
                    while (listState.layoutInfo.totalItemsCount <= 3 + idx &&
                        System.currentTimeMillis() < scadenza2
                    ) {
                        kotlinx.coroutines.delay(50)
                    }
                    highlightId = rid
                    // v1.1.74: lo scroll animato puo' essere interrotto dal
                    // dito (l'eccezione ammazzava il coroutine PRIMA del
                    // consumedRecordId e il rid restava appiccicato): try/catch
                    // con fallback allo scroll secco
                    try {
                        listState.animateScrollToItem(3 + idx)
                    } catch (e: Exception) {
                        runCatching { listState.scrollToItem(3 + idx) }
                    }
                }
                // v1.1.74: il record si consuma SOLO se e' ancora quello in
                // coda: una seconda notifica arrivata mentre si scrollava la
                // prima non deve essere cancellata dal collector della prima
                if (com.socialgrab.app.ui.home.ContentFocusBus.pendingRecordId.value == rid) {
                    com.socialgrab.app.ui.home.ContentFocusBus.consumedRecordId()
                }
            }
        }
    }

    // v1.1.50 (richiesta di Ale): a ogni RITORNO sulla Home (da un'altra
    // tab o dalla Cronologia) il caricamento infinito si RESETTA a 10 e la
    // lista torna in cima: niente centinaia di post che appesantiscono.
    LaunchedEffect(Unit) {
        // v1.1.73: se il tap su una notifica sta portando qui il focus su un
        // post, il reset NON scatta: niente scroll in cima sopra il focus
        if (com.socialgrab.app.ui.home.ContentFocusBus.pendingRecordId.value == null) {
            viewModel.resetPagination()
            listState.scrollToItem(0)
        }
    }

    // v1.1.51 (richiesta di Ale: la Home si riempiva da sola perche' l'indice
    // della lista conta anche casella del link e header): altri 10 SOLO quando
    // la sentinella in fondo alla lista entra sullo schermo.
    // v1.1.70 (richiesta di Ale): come in Cronologia, gli altri 10 si
    // caricano SOLO quando lo scroll si e' FERMATO con la sentinella sullo
    // schermo: durante il fling niente caricamenti, niente cascata.
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow {
            listState.isScrollInProgress to
                listState.layoutInfo.visibleItemsInfo.any { it.key == "load_more" }
        }.collect { (scrolling, sentinel) ->
            if (sentinel && !scrolling) viewModel.loadMore()
        }
    }

    // v1.1.41 (richiesta di Ale): "se condivido o inserisco un link deve
    // controllare se l'ho gia' scaricato prima anche se l'ho messo 3 mesi
    // prima": dialog che dice QUANDO l'ho gia' scaricato, con scelta.
    alreadyDownloaded?.let { event ->
        AlertDialog(
            onDismissRequest = { alreadyDownloaded = null },
            title = { Text("Gia' scaricato") },
            text = {
                val quando = SimpleDateFormat("dd/MM/yyyy", Locale.ITALY).format(Date(event.existing.createdAt))
                val nFile = event.existing.localPaths.count { !it.endsWith("metadata.txt") }
                Text(
                    if (nFile > 1) "Hai gia' scaricato questo post il $quando ($nFile file). Vuoi scaricarlo di nuovo?"
                    else "Hai gia' scaricato questo post il $quando. Vuoi scaricarlo di nuovo?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    alreadyDownloaded = null
                    viewModel.confirmDownloadAnyway(event.url)
                }) { Text("Scarica comunque") }
            },
            dismissButton = {
                TextButton(onClick = { alreadyDownloaded = null }) { Text("Annulla") }
            }
        )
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
        ) {
            // FIX v1.1.45 (richiesta di Ale): la barra della selezione multipla
            // resta FISSA in alto anche scorrendo la lista: prima era un item
            // della LazyColumn e scappava via con lo scroll
            if (selectionMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${selectedIds.size} selezionati",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row {
                        // v1.1.50 (richiesta di Ale): categoria a TUTTI i
                        // post selezionati in un colpo, accanto al cestino
                        IconButton(onClick = {
                            if (selectedIds.isNotEmpty()) showCategoryPicker = true
                        }) {
                            Icon(
                                Icons.Filled.Folder, "Aggiungi a categoria",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        IconButton(onClick = {
                            if (selectedIds.isNotEmpty()) showDeleteSelectedDialog = true
                        }) {
                            Icon(
                                Icons.Filled.Delete, "Elimina selezionati",
                                tint = androidx.compose.ui.graphics.Color(0xFFEF4444)
                            )
                        }
                        IconButton(onClick = {
                            selectionMode = false
                            selectedIds.clear()
                        }) {
                            Icon(
                                Icons.Filled.Close, "Chiudi selezione",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            // v1.1.60 (richiesta di Ale): barra di scorrimento a destra
            // nella Home, come nella Cronologia
            Box(modifier = Modifier.weight(1f)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            item {
                Spacer(Modifier.height(12.dp))
                Text(
                    "SocialGrab",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    "Incolla un link di Instagram, Threads o TikTok",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
            }

            item {
                OutlinedTextField(
                    value = link,
                    onValueChange = viewModel::onLinkChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("https://instagram.com/p/...") },
                    // FIX v1.1.28 (richiesta di Ale): via l'icona del link
                    // sulla sinistra ("non serve a un cazzo"), restano SOLO
                    // il pulsante Incolla e, quando c'e' del testo, la X che
                    // svuota la casella
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = {
                                val text = clipboard.getText()?.text ?: ""
                                LinkParser.firstUrlIn(text)?.let { viewModel.onLinkChange(it) }
                            }) {
                                Icon(Icons.Filled.ContentPaste, "Incolla", tint = MaterialTheme.colorScheme.primary)
                            }
                            if (link.isNotBlank()) {
                                IconButton(onClick = { viewModel.onLinkChange("") }) {
                                    Icon(Icons.Filled.Close, "Svuota casella", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp)
                )
                LinkValidationLabel(link)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GradientButton(
                        "Scarica",
                        onClick = viewModel::startDownload,
                        modifier = Modifier.weight(1f),
                        enabled = link.isNotBlank()
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Download recenti",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    TextButton(onClick = onOpenHistory) { Text("Cronologia") }
                }
            }

            if (recent.isEmpty()) {
                item { EmptyState("Nessun download ancora.\nIncolla un link qui sopra per iniziare.") }
            } else {
                items(recentShown, key = { it.id }) { content ->
                    RecentCard(
                        content = content,
                        selected = selectedIds.contains(content.id) || content.id == highlightId,
                        selectionMode = selectionMode,
                        onToggleSelect = {
                            if (selectedIds.contains(content.id)) selectedIds.remove(content.id)
                            else selectedIds.add(content.id)
                            if (selectedIds.isEmpty()) selectionMode = false
                        },
                        onLongClick = {
                            selectionMode = true
                            if (!selectedIds.contains(content.id)) selectedIds.add(content.id)
                        },
                        onDownload = { viewModel.save(content, PendingSave.GALLERY) },
                        onOpen = { openLink(context, content.originalUrl) },
                        onDelete = { viewModel.askDelete(content) },
                        onRetry = { viewModel.retryDownload(content) },
                        onCancel = { viewModel.cancelDownload(content) },
                        onOpenFile = { paths, index ->
                            viewerPaths = paths
                            viewerIndex = index
                            viewerContent = content
                            viewerPath = paths[index]
                        },
                        onSaveSingle = { path -> viewModel.saveSingleFile(content, path) },
                        onDeleteFiles = { paths, gallery -> viewModel.deleteFiles(content, paths, gallery) },
                        categories = allCategories,
                        onToggleCategory = { viewModel.toggleCategory(content, it) },
                        onRetryProfile = { viewModel.retryProfile(content) }
                    )
                }
            }
            // v1.1.51: sentinella del caricamento a 10 alla volta
            if (recent.size > visibleCount) {
                item(key = "load_more") { Spacer(Modifier.height(4.dp)) }
            }
            item { Spacer(Modifier.height(16.dp)) }
            }
            // v1.1.70 (richiesta di Ale): la barretta conta SOLO i post gia'
            // caricati (recentShown), non tutto il database: prima sembrava
            // che sotto fosse gia' caricato tutto; ora arriva in fondo e
            // risale a ogni nuova pagina di 10.
            ScrollThumb(modifier = Modifier.align(Alignment.CenterEnd), listState = listState, total = recentShown.size)
            }
        }
    }

    showDeleteDialog?.let { content ->
        // FIX v1.1.17 (richiesta di Ale): scelta se cancellare ANCHE i file
        // originali o solo il post dalla lista. Prima cancellava tutto e basta.
        AlertDialog(
            onDismissRequest = { showDeleteDialog = null; viewModel.confirmDelete(null) },
            title = { Text("Eliminare il contenuto?") },
            text = { Text("Il post esce dall'app e i suoi file dall'archivio dell'app si cancellano sempre. Con \"Post + file\" cancelli anche le copie salvate in Galleria sul telefono.") },
            confirmButton = {
                TextButton(onClick = { showDeleteDialog = null; viewModel.confirmDelete(true) }) {
                    Text("Post + file", color = Color(0xFFEF4444))
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { showDeleteDialog = null; viewModel.confirmDelete(false) }) {
                        Text("Solo post")
                    }
                    TextButton(onClick = { showDeleteDialog = null; viewModel.confirmDelete(null) }) {
                        Text("Annulla")
                    }
                }
            }
        )
    }

    if (showDeleteSelectedDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteSelectedDialog = false },
            title = { Text("Eliminare ${selectedIds.size} contenuti?") },
            text = { Text("I post escono dall'app e i loro file dall'archivio dell'app si cancellano sempre. Con \"Post + file\" cancelli anche le copie salvate in Galleria sul telefono.") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteSelectedDialog = false
                    viewModel.deleteSelected(selectedIds.toList(), deleteFiles = true)
                    selectedIds.clear()
                    selectionMode = false
                }) { Text("Post + file", color = androidx.compose.ui.graphics.Color(0xFFEF4444)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showDeleteSelectedDialog = false
                        viewModel.deleteSelected(selectedIds.toList(), deleteFiles = false)
                        selectedIds.clear()
                        selectionMode = false
                    }) { Text("Solo post") }
                    TextButton(onClick = { showDeleteSelectedDialog = false }) { Text("Annulla") }
                }
            }
        )
    }

    // Visualizzatore in-app (v1.1.17): tap su una miniatura in Home apre
    // foto/video DENTRO l'app, non piu' intent esterni che fallivano in silenzio
    // v1.1.25: dentro la foto grande ci sono i pulsanti Scarica e Chiudi,
    // e lo zoom con pizzico/doppio tap (richieste di Ale)
    // v1.1.26: swipe tra i file del post, swipe-down per chiudere, rotazione
    viewerPath?.let { _ ->
        // v1.2.14 (richiesta di Ale, 01/01/2027): anche il viewer della
        // Home osserva l'entity LIVE del post: i file che arrivano mentre
        // la foto e' aperta (download in corso, "aggiungi link") si
        // AGGIUNGONO al pager SUBITO, senza chiudere e riaprire. I file
        // gia' aperti restano al loro posto: le nuove vanno in coda
        val liveContent = viewerContent?.let { vc -> recent.firstOrNull { it.id == vc.id } ?: vc }
        val livePaths = if (liveContent != null) {
            val nuove = liveContent.localPaths.filter {
                !it.endsWith("metadata.txt") && File(it).exists() && it !in viewerPaths
            }
            if (nuove.isEmpty()) viewerPaths else viewerPaths + nuove
        } else {
            viewerPaths
        }
        MediaViewerDialog(
            paths = livePaths,
            initialIndex = viewerIndex,
            onDismiss = { viewerPath = null },
            onDownload = viewerContent?.let { c ->
                { path -> viewModel.saveSingleFile(c, path) }
            },
            // v1.2.12 (richiesta di Ale): la foto 4K va SUBITO DOPO
            // l'originale tra le foto del post (se l'originale e' la 1, la
            // 4K e' la 2), non in coda come ultima
            onUpscaled = { originale, newPath ->
                val idx = viewerPaths.indexOf(originale)
                viewerPaths = if (idx >= 0) {
                    viewerPaths.toMutableList().apply { add(idx + 1, newPath) }
                } else {
                    (viewerPaths + newPath).distinct()
                }
                viewerContent?.let { c -> viewModel.addMediaPathAfter(c.id, originale, newPath) }
            }
        )
    }

    // v1.1.18: salvare in Galleria anche nella cartella della categoria?
    showCategoryFolderDialog?.let { content ->
        val firstCat = content.categories.firstOrNull().orEmpty()
        AlertDialog(
            onDismissRequest = {
                showCategoryFolderDialog = null
                viewModel.saveFolderChoice(false)
            },
            title = { Text("Cartella della categoria?") },
            text = {
                Text(
                    "Questo post e' nella categoria \"$firstCat\".\n" +
                        "Creare la cartella SocialGrab/$firstCat anche sul telefono " +
                        "e salvare lì i file?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showCategoryFolderDialog = null
                    viewModel.saveFolderChoice(true)
                }) { Text("Sì, cartella $firstCat") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showCategoryFolderDialog = null
                    viewModel.saveFolderChoice(false)
                }) { Text("No, normale") }
            }
        )
    }

    if (showDuplicateDialog) {
        AlertDialog(
            onDismissRequest = { showDuplicateDialog = false; viewModel.confirmDuplicate(false) },
            title = { Text("File già presente") },
            text = { Text("Un file con lo stesso nome esiste già. Vuoi sovrascriverlo o saltare?") },
            confirmButton = {
                TextButton(onClick = { showDuplicateDialog = false; viewModel.confirmDuplicate(true) }) {
                    Text("Sì, sovrascrivi")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDuplicateDialog = false; viewModel.confirmDuplicate(false) }) { Text("Salta") }
            }
        )
    }

    // v1.1.50 (richiesta di Ale): categoria a tutti i post selezionati
    if (showCategoryPicker) {
        CategoryPickerDialog(
            categories = allCategories,
            onPick = { cat ->
                viewModel.addCategoryToSelected(selectedIds.toList(), cat)
                showCategoryPicker = false
                selectionMode = false
                selectedIds.clear()
            },
            onDismiss = { showCategoryPicker = false }
        )
    }
}

@Composable
private fun LinkValidationLabel(link: String) {
    val info = if (link.isBlank()) null else LinkParser.infoFor(link.trim())
    val text = when {
        link.isBlank() -> "Riconosco link di Instagram, Threads e TikTok"
        info == null -> "Link non valido o piattaforma non supportata"
        else -> buildString {
            append(when (info.platform) {
                com.socialgrab.app.data.Platform.INSTAGRAM -> "Instagram"
                com.socialgrab.app.data.Platform.THREADS -> "Threads"
                com.socialgrab.app.data.Platform.TIKTOK -> "TikTok"
                else -> "?"
            })
            append(" · ")
            append(when (info.contentType) {
                ContentType.PHOTO -> "Post foto"
                ContentType.VIDEO -> "Video / Reel"
                ContentType.CAROUSEL -> "Carosello"
                ContentType.STORY -> "Storia"
                ContentType.HIGHLIGHT -> "Storie in evidenza"
                ContentType.ALBUM -> "Album foto"
                ContentType.PROFILE -> "Profilo"
                ContentType.UNKNOWN -> "Contenuto"
            })
        }
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (info == null && link.isNotBlank()) Color(0xFFEF4444)
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, start = 4.dp)
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentCard(
    content: ContentEntity,
    selected: Boolean,
    selectionMode: Boolean,
    onToggleSelect: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onOpenFile: (List<String>, Int) -> Unit,
    onSaveSingle: (String) -> Unit,
    onDeleteFiles: (List<String>, Boolean) -> Unit,
    categories: List<String> = emptyList(),
    onToggleCategory: (String) -> Unit = {},
    onRetryProfile: () -> Unit = {}
) {
    // v1.1.52 (richiesta di Ale): "aggiungi link clicca qui" nel riquadro
    var showAddLinks by remember { mutableStateOf(false) }
    var showSites by remember { mutableStateOf(false) }
    // v1.1.73 (richiesta di Ale): sezione del profilo aperta nel riquadro
    // (chip Post/Storie/Evidenze/Profilo) + dialog dei falliti
    var profileSection by remember { mutableStateOf<String?>(null) }
    var showFailedDialog by remember { mutableStateOf(false) }
    if (showAddLinks) {
        AddLinksDialog(content, { showAddLinks = false })
    }
    if (showSites) {
        AddLinksDialog(content, { showSites = false }, sitesMode = true)
    }
    // v1.1.73: resoconto degli elementi del profilo non scaricati
    if (showFailedDialog) {
        AlertDialog(
            onDismissRequest = { showFailedDialog = false },
            title = { Text(content.failedItems.size.toString() + " non scaricati") },
            text = {
                LazyColumn(Modifier.height(320.dp)) {
                    items(content.failedItems.size) { i ->
                        val parti = content.failedItems[i].split("|", limit = 2)
                        Text(
                            text = parti[0].take(70) + "\n" + parti.getOrElse(1) { "?" }.take(120),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFEF4444),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showFailedDialog = false
                    onRetryProfile()
                }) { Text("Riprova i falliti") }
            },
            dismissButton = {
                TextButton(onClick = { showFailedDialog = false }) { Text("Chiudi") }
            }
        )
    }
    val baseModifier = if (selected) Modifier.fillMaxWidth().border(
        2.dp, AccentCyan, RoundedCornerShape(20.dp)
    ) else Modifier.fillMaxWidth()
    Card(
        modifier = baseModifier.combinedClickable(
            onClick = { if (selectionMode) onToggleSelect() else ContentFocusBus.requestOpen(content) },
            onLongClick = onLongClick
        ),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // v1.1.73 (richiesta di Ale): nome dell'account SOPRA le foto del
            // post, come in Cronologia (il dato c'e' gia' nel database)
            if (content.author.isNotBlank()) {
                Text(
                    content.author.trim(),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // v1.1.73: chip delle sezioni del profilo (Post/Storie/Evidenze/
            // Profilo): filtrano le miniature e il viewer di QUESTO riquadro
            if (content.contentType == ContentType.PROFILE) {
                val sezioni = listOf("posts", "stories", "highlights", "profile")
                val etichette = mapOf("posts" to "Post", "stories" to "Storie", "highlights" to "Evidenze", "profile" to "Profilo")
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = profileSection == null,
                        onClick = { profileSection = null },
                        label = {
                            Text(
                                "Tutti (" + content.localPaths.count { !it.endsWith("metadata.txt") && File(it).exists() } + ")",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    )
                    sezioni.forEach { sec ->
                        val n = content.localPaths.count {
                            !it.endsWith("metadata.txt") && File(it).exists() && it.contains("/" + sec + "/")
                        }
                        if (n > 0) {
                            FilterChip(
                                selected = profileSection == sec,
                                onClick = { profileSection = if (profileSection == sec) null else sec },
                                label = {
                                    Text(etichette[sec] + " (" + n + ")", style = MaterialTheme.typography.labelSmall)
                                }
                            )
                        }
                    }
                }
                // v1.2.19 (richiesta di Ale): "Controlla aggiornamenti" sul
                // profilo gia' salvato: ri-scan del profilo, i file che ci
                // sono gia' NON si riscaricano (manifest di dedup) e il
                // worker notifica quanti file NUOVI sono arrivati (o "niente
                // di nuovo")
                if (content.status == ContentStatus.SAVED_LOCALLY) {
                    TextButton(
                        onClick = onRetryProfile,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Controlla aggiornamenti", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            // v1.1.73 (richiesta di Ale): quanti elementi del profilo NON sono
            // arrivati, sempre visibili: tap = resoconto + Riprova i falliti
            if (content.failedItems.isNotEmpty()) {
                Text(
                    content.failedItems.size.toString() + " non scaricati (tocca per i dettagli)",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFEF4444),
                    modifier = Modifier.combinedClickable(
                        onClick = { showFailedDialog = true },
                        onLongClick = { }
                    )
                )
            }
            val hasFiles = content.localPaths.any { File(it).exists() && !it.endsWith("metadata.txt") }
            if (hasFiles) {
                MediaThumbnails(
                    content = content,
                    onOpenFile = onOpenFile,
                    onSaveSingle = onSaveSingle,
                    onDeleteFiles = onDeleteFiles,
                    sectionFilter = if (content.contentType == ContentType.PROFILE) profileSection else null
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!hasFiles) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center
                    ) {
                        // FIX v1.1.25: i record video hanno thumbnailPath che
                        // punta al file .mp4 (Coil non lo decodifica = scatola
                        // vuota in home). Uso la thumb leggera del worker, con
                        // fallback cover.jpg / 1.jpg (richiesta di Ale)
                        val context = LocalContext.current
                        val rawThumb = content.thumbnailPath
                        val thumbIsUsable = rawThumb != null && File(rawThumb).exists() &&
                            !rawThumb.endsWith(".mp4") && !rawThumb.endsWith(".webm")
                        val thumbFile = if (thumbIsUsable) {
                            File(rawThumb!!)
                        } else {
                            val thumbsDir = File(File(context.filesDir, "thumbs"), content.id.toString())
                            listOf(
                                File(thumbsDir, "cover.jpg"),
                                File(thumbsDir, "1.jpg")
                            ).firstOrNull { it.exists() }
                        }
                        if (thumbFile != null) {
                            AsyncImage(
                                model = thumbFile,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else if (content.status == ContentStatus.QUEUED ||
                            content.status == ContentStatus.EXTRACTING ||
                            content.status == ContentStatus.DOWNLOADING
                        ) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.primary)
                        } else {
                            TypeIcon(content.contentType)
                        }
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(PlatformLabel(content.platform), style = MaterialTheme.typography.titleSmall)
                    StatusBadge(content.status, content.viaExternal)
                }
                // FIX v1.1.26 (richiesta di Ale): tenere premuto sul LINK lo
                // copia negli appunti; il long-press sul resto della card
                // continua ad attivare la selezione multipla
                val cardContext = LocalContext.current
                val cardClipboard = LocalClipboardManager.current
                Text(
                    content.originalUrl,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.combinedClickable(
                        onClick = { },
                        onLongClick = {
                            cardClipboard.setText(androidx.compose.ui.text.AnnotatedString(content.originalUrl))
                            android.widget.Toast.makeText(
                                cardContext, "Link copiato negli appunti", android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                )
                if (content.errorMessage != null) {
                    Text(
                        content.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFEF4444),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        // v1.1.57: context per aprire la WebView manuale dei siti
        val manualContext = LocalContext.current
        Column(Modifier.padding(start = 2.dp, bottom = 2.dp)) {
            // FIX v1.1.45 (richiesta di Ale): X rossa per ABBANDONARE il
            // download di questo post: smette di operare, passa al prossimo
            // in coda e il post resta col Riprova pronto
            if (content.status == ContentStatus.QUEUED ||
                content.status == ContentStatus.EXTRACTING ||
                content.status == ContentStatus.DOWNLOADING
            ) {
                IconButton(onClick = onCancel) {
                    Icon(
                        Icons.Filled.Close, "Interrompi questo download",
                        tint = Color(0xFFEF4444)
                    )
                }
            }
            ContentCardActions(
                content = content,
                onDownload = onDownload,
                onOpen = onOpen,
                onDelete = onDelete,
                onRetry = onRetry,
                onSites = { showSites = true },
                // v1.1.57 (direttiva di Ale): WebView MANUALE dei siti di
                // download, il file che Ale scarica finisce nel post
                onManual = {
                    manualContext.startActivity(
                        Intent(manualContext, ManualSiteActivity::class.java)
                            .putExtra(ManualSiteActivity.EXTRA_RECORD_ID, content.id)
                    )
                }
            )
            // v1.1.50 (richiesta di Ale): chip delle categorie DENTRO il
            // riquadro, sotto Riprova/Apri: tap = il post entra in quella
            // categoria al volo (evidenziato = gia' dentro, tap di nuovo
            // lo toglie)
            if (categories.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    categories.forEach { cat ->
                        FilterChip(
                            selected = content.categories.contains(cat),
                            onClick = { onToggleCategory(cat) },
                            label = { Text(cat, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
            // v1.1.52 (richiesta di Ale): aggiungi file a mano a QUESTO post
            // (scritta piccola, cliccabile solo il "qui")
            AddLinkLine { showAddLinks = true }
        }
        }
    }
}

private fun openLink(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
    }
}

/**
 * v1.1.60 (richiesta di Ale): barra di scorrimento a destra nella Home,
 * la stessa della Cronologia: dimensione = quanto si vede rispetto al
 * totale, posizione = primo elemento visibile rispetto al resto.
 */
@Composable
private fun ScrollThumb(
    modifier: Modifier = Modifier,
    listState: LazyListState,
    total: Int
) {
    if (total <= 0) return
    val info = listState.layoutInfo
    val first = info.visibleItemsInfo.firstOrNull() ?: return
    val onScreen = info.visibleItemsInfo.size
    if (onScreen <= 0) return
    var trackH by remember { mutableStateOf(0f) }
    val thumbFrac = (onScreen.toFloat() / total).coerceIn(0.08f, 1f)
    val denom = (total - onScreen).coerceAtLeast(1)
    val firstFrac = (first.index.toFloat() / denom).coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(14.dp)
            .onGloballyPositioned { trackH = it.size.height.toFloat() }
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .width(3.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(2.dp))
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .graphicsLayer { translationY = firstFrac * trackH * (1f - thumbFrac) }
                .width(3.dp)
                .fillMaxHeight(thumbFrac)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f), RoundedCornerShape(2.dp))
        )
    }
}
