package com.socialgrab.app.ui.history

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform
import com.socialgrab.app.ui.ManualSiteActivity
import com.socialgrab.app.ui.components.AddLinksDialog
import com.socialgrab.app.ui.components.AddLinkLine
import com.socialgrab.app.ui.components.CategoryPickerDialog
import com.socialgrab.app.ui.components.EmptyState
import com.socialgrab.app.ui.components.MediaViewerDialog
import com.socialgrab.app.ui.components.PlatformLabel
import com.socialgrab.app.ui.components.StatusBadge
import com.socialgrab.app.ui.components.TypeIcon
import com.socialgrab.app.ui.components.TypeLabel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    categoryFilter: String? = null,
    onClearCategoryFilter: () -> Unit = {},
    // v1.1.60 (richiesta di Ale): scorri col dito da sinistra verso
    // destra = indietro
    onClose: () -> Unit = {}
) {
    val viewModel: HistoryViewModel = viewModel { HistoryViewModel() }
    val contents by viewModel.contents.collectAsState()
    // v1.1.41: i post visibili (paginati 20 alla volta)
    val shown by viewModel.shown.collectAsState()
    val filters by viewModel.filters.collectAsState()
    val allCategories by viewModel.categories.collectAsState()
    val errorCount by viewModel.errorCount.collectAsState()

    // v1.1.18: filtro categoria arrivato dalla sezione Categorie
    LaunchedEffect(categoryFilter) {
        viewModel.setCategory(categoryFilter)
    }

    // v1.1.50 (richiesta di Ale): a ogni apertura della Cronologia si
    // riparte dalla PRIMA pagina (20 post), non da dove era rimasta
    LaunchedEffect(Unit) {
        viewModel.resetPagination()
    }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    var showClearDialog by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<ContentEntity?>(null) }

    // FIX v1.1.45 (richiesta di Ale): un tap su un post della Home apre qui
    // il dettaglio dello stesso post
    LaunchedEffect(Unit) {
        com.socialgrab.app.ui.home.ContentFocusBus.open.collect { c ->
            if (c != null) {
                detail = c
                com.socialgrab.app.ui.home.ContentFocusBus.consumed()
            }
        }
    }

    // FIX v1.1.21 (richieste di Ale): selezione multipla dei POST in
    // Cronologia (long-press su un post), cancellazione a scelta e back
    // che annulla la selezione
    var selectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<Long>() }
    var showDeleteSelectedDialog by remember { mutableStateOf(false) }
    var showCategoryPicker by remember { mutableStateOf(false) }
    var showMergeDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selectedIds.clear()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        // v1.1.60 (richiesta di Ale): swipe col dito da sinistra verso
        // destra = indietro, come il tasto Samsung (in selezione multipla
        // prima annulla la selezione)
        var swipeX by remember { mutableStateOf(0f) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { swipeX = 0f },
                        onDragEnd = {
                            if (swipeX > 100.dp.toPx()) {
                                if (selectionMode) {
                                    selectionMode = false
                                    selectedIds.clear()
                                } else {
                                    onClose()
                                }
                            }
                            swipeX = 0f
                        },
                        onDragCancel = { swipeX = 0f }
                    ) { _, d ->
                        if (d > 0) swipeX += d else swipeX = 0f
                    }
                }
        ) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Cronologia",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                TextButton(onClick = { showClearDialog = true }) { Text("Svuota") }
            }

            OutlinedTextField(
                value = filters.query,
                onValueChange = viewModel::setQuery,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Cerca: link, autore, didascalia, categoria") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp)
            )
            Spacer(Modifier.height(8.dp))

            // v1.1.50 (richiesta di Ale, urlata): i post non scaricati NON
            // sono piu' un chip sepolto in fondo a una riga che scorre: sono
            // un BANNER a tutta larghezza sotto la ricerca, e compare SOLO
            // se ci sono post in errore. Tap = li vedi tutti; col filtro
            // attivo diventa "toccami per vedere tutti".
            // v1.1.51 (richiesta di Ale): la sezione dei non scaricati ha
            // SEMPRE il suo banner (pure mentre tutto e' in riscarica) e
            // accanto il pulsante RIPROVA TUTTI: un tap e tutti i post in
            // errore tornano in coda, il primo subito e gli altri dietro.
            if (filters.errorOnly) {
                val nError = contents.count { it.status == ContentStatus.ERROR }
                val nRetry = contents.size - nError
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { viewModel.setErrorFilter(false) },
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            if (nRetry > 0) "Post non scaricati: $nError in errore, $nRetry in riscarica. Tocca qui per vedere tutti."
                            else "Stai vedendo solo i $nError post non scaricati. Tocca qui per vedere tutti.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                    Button(
                        onClick = { viewModel.retryAll() },
                        enabled = nError > 0,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                    ) {
                        Text(
                            "RIPROVA TUTTI ($nError)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            } else if (errorCount > 0) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { viewModel.setErrorFilter(true) },
                        color = Color(0x26EF4444)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Filled.Warning, null,
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (errorCount == 1) "1 POST NON SCARICATO: tocca per rivederlo"
                                else "$errorCount POST NON SCARICATI: tocca per rivederli",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFEF4444)
                            )
                        }
                    }
            }
            if (filters.errorOnly || errorCount > 0) {
                Spacer(Modifier.height(8.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = filters.platform == null,
                    onClick = { viewModel.setPlatform(null) },
                    label = { Text("Tutte") }
                )
                FilterChip(
                    selected = filters.platform == Platform.INSTAGRAM,
                    onClick = { viewModel.setPlatform(Platform.INSTAGRAM) },
                    label = { Text("Instagram") }
                )
                FilterChip(
                    selected = filters.platform == Platform.THREADS,
                    onClick = { viewModel.setPlatform(Platform.THREADS) },
                    label = { Text("Threads") }
                )
                FilterChip(
                    selected = filters.platform == Platform.TIKTOK,
                    onClick = { viewModel.setPlatform(Platform.TIKTOK) },
                    label = { Text("TikTok") }
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = filters.typeFilter == null,
                    onClick = { viewModel.setType(null) },
                    label = { Text("Ogni tipo") }
                )
                listOf(
                    "PHOTO" to "Foto",
                    "VIDEO" to "Video",
                    "CAROUSEL" to "Carosello",
                    "STORY" to "Storia",
                    "ALBUM" to "Album"
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = filters.typeFilter == key,
                        onClick = { viewModel.setType(if (filters.typeFilter == key) null else key) },
                        label = { Text(label) }
                    )
                }
                // v1.1.50 (richiesta di Ale): il chip "Non scaricati" e'
                // STATO SPOSTATO: ora e' il banner rosso sotto la ricerca,
                // sempre visibile quando ci sono errori
            }
            Spacer(Modifier.height(8.dp))

            // v1.1.18: filtro per categoria (le categorie di Ale)
            if (allCategories.isNotEmpty() || filters.category != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = filters.category == null,
                        onClick = { viewModel.setCategory(null); if (categoryFilter != null) onClearCategoryFilter() },
                        label = { Text("Tutte le categorie") }
                    )
                    FilterChip(
                        selected = filters.category == "",
                        onClick = { viewModel.setCategory("") },
                        label = { Text("Senza categoria") }
                    )
                    allCategories.forEach { cat ->
                        FilterChip(
                            selected = filters.category == cat,
                            onClick = {
                                if (filters.category == cat) {
                                    viewModel.setCategory(null); if (categoryFilter != null) onClearCategoryFilter()
                                } else {
                                    viewModel.setCategory(cat)
                                }
                            },
                            label = { Text(cat) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // FIX v1.1.21: barra della selezione multipla (come in Home)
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
                        // v1.1.68 (richiesta di Ale: "voglio unire 2 o piu'
                        // post"): unisce tutti i selezionati dentro il
                        // PRIMO che hai toccato (i file di tutti finiscono
                        // li', le info restano quelle del primo)
                        IconButton(onClick = {
                            if (selectedIds.size >= 2) showMergeDialog = true
                        }) {
                            Icon(
                                Icons.Filled.Merge, "Unisci nel primo",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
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
                                tint = Color(0xFFEF4444)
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

            if (contents.isEmpty()) {
                EmptyState("Nessun contenuto in cronologia con questi filtri.")
            } else {
                // v1.1.41 (richiesta di Ale): "una ventina alla volta... quando
                // scendo se ne caricano altri 20... una barretta che mi faccia
                // capire quanto sto scendendo": paginazione + indicatore.
                Box(modifier = Modifier.weight(1f)) {
                    val listState = rememberLazyListState()
                    // v1.1.50: a ogni apertura si torna in cima alla lista
                    LaunchedEffect(Unit) { listState.scrollToItem(0) }
                    // v1.1.51 (richiesta di Ale: la cronologia si riempiva da
                    // sola): altri 20 SOLO quando la sentinella in fondo alla
                    // lista entra sullo schermo, cioe' quando si arriva davvero
                    // in fondo a quelli gia' caricati.
                    // v1.1.70 (richiesta di Ale, URLATA: "20 post alla
                    // volta, NON te lo voglio ripetere piu'"): gli altri 20 si
                    // caricano SOLO quando lo scroll si e' FERMATO con la
                    // sentinella sullo schermo. Durante il fling non si carica
                    // piu' niente: una scorsa veloce non si porta piu' dietro
                    // tutti i post in cascata, ogni fermata carica UNA pagina
                    // di 20 e si ferma li'.
                    LaunchedEffect(Unit) {
                        androidx.compose.runtime.snapshotFlow {
                            listState.isScrollInProgress to
                                listState.layoutInfo.visibleItemsInfo.any { it.key == "load_more" }
                        }.collect { (scrolling, sentinel) ->
                            if (sentinel && !scrolling) viewModel.loadMore()
                        }
                    }
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                    items(shown, key = { it.id }) { content ->
                        HistoryCard(
                            content = content,
                            selectionMode = selectionMode,
                            selected = selectedIds.contains(content.id),
                            onClick = {
                                if (selectionMode) {
                                    if (selectedIds.contains(content.id)) selectedIds.remove(content.id)
                                    else selectedIds.add(content.id)
                                    if (selectedIds.isEmpty()) selectionMode = false
                                } else {
                                    detail = content
                                }
                            },
                            onLongClick = {
                                selectionMode = true
                                if (!selectedIds.contains(content.id)) selectedIds.add(content.id)
                            },
                            onRetry = { viewModel.retryDownload(content) }
                        )
                    }
                        // v1.1.51: sentinella del caricamento a 20 alla volta
                        // v1.1.60 (richiesta di Ale: "continua a caricare
                        // tutti i post insieme"): la sentinella ora si VEDE
                        // (caricamento in corso) e il loadMore ha un freno
                        // anti-cascata nel ViewModel
                        if (contents.size > shown.size) {
                            item(key = "load_more") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "Carico altri post...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        item { Spacer(Modifier.height(16.dp)) }
                    }
                    // v1.1.71 (richiesta di Ale): barretta ONESTA come in Home:
                    // conta i post CARICATI (shown), non tutti quelli del DB
                    ScrollThumb(modifier = Modifier.align(Alignment.CenterEnd), listState = listState, total = shown.size)
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Svuotare la cronologia?") },
            text = { Text("Verranno eliminati tutti i contenuti e i file in archivio locale.") },
            confirmButton = {
                TextButton(onClick = { showClearDialog = false; viewModel.clearAll() }) { Text("Svuota") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Annulla") }
            }
        )
    }

    // FIX v1.1.21: cancellazione dei post selezionati con la scelta dei file
    if (showDeleteSelectedDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteSelectedDialog = false },
            title = { Text("Eliminare ${selectedIds.size} contenuti?") },
            text = { Text("Il post esce dall'app e i suoi file dall'archivio dell'app si cancellano sempre. Con \"Post + file\" cancelli anche le copie salvate in Galleria sul telefono.") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteSelectedDialog = false
                    viewModel.deleteSelected(selectedIds.toList(), deleteFiles = true)
                    selectedIds.clear()
                    selectionMode = false
                }) { Text("Post + file", color = Color(0xFFEF4444)) }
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

    // v1.1.68 (richiesta di Ale): unione dei post selezionati nel primo
    if (showMergeDialog) {
        AlertDialog(
            onDismissRequest = { showMergeDialog = false },
            title = { Text("Unire ${selectedIds.size} post?") },
            text = { Text("Tutti i file finiscono nel primo post che hai selezionato, che resta l'unico con account, link e informazioni. Gli altri post vengono eliminati. Le copie gia' salvate in Galleria restano sul telefono.") },
            confirmButton = {
                TextButton(onClick = {
                    showMergeDialog = false
                    val ids = selectedIds.toList()
                    viewModel.mergeSelected(ids) { ok ->
                        Toast.makeText(
                            context,
                            if (ok) "Post uniti" else "Unione non riuscita",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    selectedIds.clear()
                    selectionMode = false
                }) { Text("Unisci") }
            },
            dismissButton = {
                TextButton(onClick = { showMergeDialog = false }) { Text("Annulla") }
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

    detail?.let { snap ->
        // v1.2.14 (richiesta di Ale, 01/01/2027: "voglio che si carichi
        // TUTTO in automatico, live"): il dettaglio non mostra piu' la
        // FOTOGRAFIA dell'entity scattata all'apertura ma l'entity VIVA
        // del DB, risolta ogni recomposizione dalla lista osservata: se
        // il post cambia mentre il dialog e' aperto (download che
        // aggiunge file, "aggiungi link" che ne scarica altri) il
        // dettaglio si aggiorna DA SOLO, senza uscire e rientrare
        val content = contents.firstOrNull { it.id == snap.id } ?: snap
        DetailDialog(
            content = content,
            allCategories = allCategories,
            onDismiss = { detail = null },
            onOpen = { context.startActivity(Intent(Intent.ACTION_VIEW, content.originalUrl.toUri())) },
            onReload = {
                viewModel.retryDownload(content)
                detail = null
            },
            onDelete = { deleteFiles ->
                viewModel.delete(content, deleteFiles)
                detail = null
            },
            onDeleteFiles = { paths, gallery ->
                viewModel.deleteFiles(content, paths, gallery) { updated ->
                    detail = updated
                }
            },
            onSaveToGallery = { paths, onDone, categoryFolder ->
                viewModel.saveToGallery(content, paths, onDone, categoryFolder)
            },
            onSetCategories = { cats ->
                viewModel.setCategories(content, cats)
            },
            onRecoverName = { viewModel.recoverAuthorNow(content) },
            onAddMediaPath = { originale, newPath ->
                viewModel.addMediaPathAfter(content.id, originale, newPath) { updated ->
                    detail = updated
                }
            },
            onCheckUpdates = {
                viewModel.checkProfileUpdates(content)
                detail = null
            }
        )
    }
}

/**
 * FIX v1.1.16 (richieste di Ale):
 * - il nome dell'ACCOUNT (autore) in alto a sinistra nella card
 * - anteprima con la miniatura LEGGERA (thumbs/{id}/cover.jpg), non l'originale
 * FIX v1.1.21 (richieste di Ale):
 * - long-press = selezione multipla dei post (come in Home)
 * - per i post video senza cover.jpg si usa la miniatura del primo file
 *   (il frame del video), niente piu' icona al posto della thumb
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryCard(
    content: ContentEntity,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onRetry: (() -> Unit)? = null
) {
    val context = LocalContext.current
    // v1.1.52 (richiesta di Ale): "aggiungi link clicca qui" anche in Cronologia
    var showAddLinks by remember { mutableStateOf(false) }
    var showSites by remember { mutableStateOf(false) }
    if (showAddLinks) {
        AddLinksDialog(content, { showAddLinks = false })
    }
    if (showSites) {
        AddLinksDialog(content, { showSites = false }, sitesMode = true)
    }
    val cardShape = RoundedCornerShape(18.dp)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, cardShape)
                else Modifier
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = cardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
            else MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                val coverThumb = File(
                    File(context.filesDir, "thumbs"),
                    content.id.toString() + "/cover.jpg"
                )
                // FIX v1.1.21: per i vecchi post video (scaricati prima del fix
                // della cover) si usa la miniatura del primo file: il frame
                // del video estratto da MediaMetadataRetriever
                val firstFileThumb = File(
                    File(context.filesDir, "thumbs"),
                    content.id.toString() + "/1.jpg"
                )
                val thumb = content.thumbnailPath
                when {
                    coverThumb.exists() -> AsyncImage(model = coverThumb, contentDescription = null, modifier = Modifier.size(56.dp))
                    firstFileThumb.exists() -> AsyncImage(model = firstFileThumb, contentDescription = null, modifier = Modifier.size(56.dp))
                    thumb != null && File(thumb).exists() -> AsyncImage(model = File(thumb), contentDescription = null, modifier = Modifier.size(56.dp))
                    else -> TypeIcon(content.contentType)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                // Nome dell'account da cui e' stato scaricato il post
                Text(
                    content.author.ifBlank { PlatformLabel(content.platform) },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(PlatformLabel(content.platform), style = MaterialTheme.typography.titleSmall)
                    TypeLabel(content.platform, content.contentType)
                    StatusBadge(content.status, content.viaExternal)
                }
                Text(
                    SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY).format(Date(content.createdAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // FIX v1.1.26 (richiesta di Ale): tenere premuto sul LINK lo
                // copia negli appunti; il long-press sul resto del riquadro
                // continua ad attivare la selezione multipla
                val clipboard = LocalClipboardManager.current
                Text(
                    content.originalUrl,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.combinedClickable(
                        onClick = { },
                        onLongClick = {
                            clipboard.setText(AnnotatedString(content.originalUrl))
                            Toast.makeText(context, "Link copiato negli appunti", Toast.LENGTH_SHORT).show()
                        }
                    )
                )
            }
            if (content.savedToGallery) {
                Icon(Icons.Filled.PhotoLibrary, "Salvato in galleria", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
        // FIX v1.1.26 (richiesta di Ale): nel riquadro della cronologia, PRIMA
        // di aprire il post, c'e' il pulsantino per aprire il link nell'app
        // corrispondente (Instagram/Threads/TikTok), come nelle card della home
        //
        // FIX v1.1.63 (il "spazio inutile" nei post con errore, diagnosticato
        // dal pixel dello screenshot): questa riga NON scorreva in orizzontale.
        // Con 4 TextButton piu' la scritta "aggiungi link clicca qui" la Row
        // finiva la larghezza: AddLinkLine si ritrovava con ~2dp e il suo testo
        // andava a capo per 20+ righe verticali, rendendo la Row (e quindi la
        // CARD) alta quanto lo schermo, con i bottoni centrati in mezzo al
        // vuoto. Ora la riga scorre in orizzontale come nella Home (v1.1.25):
        // niente wrap, la card torna compatta.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 4.dp)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, content.originalUrl.toUri()))
                    }
                },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(15.dp))
                Text(" Apri nell'app", style = MaterialTheme.typography.labelMedium)
            }
            // FIX v1.1.46 (richiesta di Ale): accanto ad "Apri nell'app" il
            // Riprova sui post in errore, direttamente dal riquadro
            if (content.status == ContentStatus.ERROR && onRetry != null) {
                TextButton(
                    onClick = onRetry,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(32.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(15.dp))
                    Text(" Riprova", style = MaterialTheme.typography.labelMedium)
                }
            }
            // v1.1.53 (direttiva di Ale): "Prova coi siti" anche nel riquadro
            // della cronologia, per OGNI post (nuovo o gia' in archivio)
            TextButton(
                onClick = { showSites = true },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Icon(Icons.Filled.Language, null, Modifier.size(15.dp))
                Text(" Prova coi siti", style = MaterialTheme.typography.labelMedium)
            }
            // v1.1.60 (richiesta di Ale): "Siti a mano" anche sui riquadri
            // della Cronologia, come nella Home
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(context, ManualSiteActivity::class.java)
                            .putExtra(ManualSiteActivity.EXTRA_RECORD_ID, content.id)
                    )
                },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Icon(Icons.Filled.Public, null, Modifier.size(15.dp))
                Text(" Siti a mano", style = MaterialTheme.typography.labelMedium)
            }
            // v1.1.52 (richiesta di Ale): aggiungi file a mano a QUESTO post
            AddLinkLine { showAddLinks = true }
        }
    }
}

/**
 * Dettaglio del post a schermo intero DENTRO l'app (v1.1.16):
 * - griglia con le miniature leggere, tap su una foto = la vedi a schermo
 *   intero nell'app, tap su un video = parte il player nell'app
 * - selezione multipla: spunti sulle foto, "salva in galleria" solo quelle
 *   scelte (1, 3, 4... anche in un post da 20 file)
 * - cancellazione a scelta: post + file, oppure solo post (i file restano)
 */
@Composable
private fun DetailDialog(
    content: ContentEntity,
    allCategories: List<String>,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onReload: () -> Unit,
    onDelete: (deleteFiles: Boolean) -> Unit,
    onDeleteFiles: (paths: List<String>, deleteGallery: Boolean) -> Unit,
    onSaveToGallery: (paths: List<String>, onDone: (String) -> Unit, categoryFolder: String?) -> Unit,
    onSetCategories: (List<String>) -> Unit,
    onRecoverName: () -> Unit,
    // v1.2.6: registra la foto 4K nel post aperto della Cronologia
    // v1.2.12: riceve anche l'originale: la 4K va SUBITO DOPO
    onAddMediaPath: (originale: String, nuova: String) -> Unit,
    // v1.2.19 (richiesta di Ale): "Controlla aggiornamenti" sul profilo
    onCheckUpdates: () -> Unit = {}
) {
    val context = LocalContext.current
    var viewer by remember { mutableStateOf<String?>(null) }
    // FIX v1.1.26: indice del file aperto nel viewer, per lo swipe tra i file
    var viewerIndex by remember { mutableStateOf(0) }
    var selectMode by remember { mutableStateOf(false) }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    var confirmDelete by remember { mutableStateOf(false) }
    var askFiles by remember { mutableStateOf(false) }
    // v1.1.36: cancellazione dei file selezionati (singoli) nel post
    var warnDeleteAllFiles by remember { mutableStateOf(false) }
    var askGalleryCopies by remember { mutableStateOf(false) }
    var confirmDeleteFiles by remember { mutableStateOf(false) }
    // v1.1.18: categorie/tag + cartella categoria al salvataggio
    var showCategories by remember { mutableStateOf(false) }
    var askSaveFolder by remember { mutableStateOf(false) }
    val pendingSavePaths = remember { mutableStateListOf<String>() }
    // v1.1.60 (richiesta di Ale): "aggiungi link" anche dal post aperto
    var showAddLinks by remember { mutableStateOf(false) }
    // v1.1.62 (richiesta di Ale): "Prova coi siti" dal post aperto senza file
    var showSites by remember { mutableStateOf(false) }
    // v1.2.19 (richiesta di Ale): sezione del profilo aperta nel dettaglio
    // (chip Post/Storie/Evidenze/Profilo), come nel riquadro della Home
    var profileSection by remember { mutableStateOf<String?>(null) }

    fun doSave(paths: List<String>, folder: String?) {
        onSaveToGallery(paths, { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }, folder)
    }
    fun saveWithFolderQuestion(paths: List<String>) {
        if (content.categories.isEmpty()) {
            doSave(paths, null)
        } else {
            pendingSavePaths.clear()
            pendingSavePaths.addAll(paths)
            askSaveFolder = true
        }
    }

    // FIX v1.1.41 (screenshot di Ale): la chiave era content.id, che NON
    // cambia quando si cancellano file singoli: le miniature cancellate
    // restavano "fantasma" finche' il dettaglio non si riapriva. La chiave
    // e' la lista dei file: cancellare un file rinfresca la griglia subito.
    // v1.2.21: distinct() perche' i record profilo avvelenati dalle versioni
    // precedenti possono avere lo stesso file 2 volte in localPaths (il
    // crash "Key already used" della griglia): qui si cura anche il passato.
    val files = remember(content.localPaths) {
        content.localPaths.filter { !it.endsWith("metadata.txt") && File(it).exists() }.distinct()
    }
    // v1.2.19: file della sezione del profilo aperta (la griglia mostra solo
    // quelli; viewer e "Scarica tutto" continuano a vedere TUTTI i file)
    val gridFiles = if (content.contentType == ContentType.PROFILE && profileSection != null) {
        files.filter { it.contains("/" + profileSection + "/") }
    } else files
    val thumbsDir = remember(content.id) {
        File(File(context.filesDir, "thumbs"), content.id.toString())
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // FIX v1.1.21 (richiesta di Ale): DENTRO il Dialog il BackHandler
        // intercetta il tasto indietro / gesto dal bordo: se la selezione dei
        // file e' attiva si esce dalla selezione e si RESTA nel post
        // (il back con selezione spenta chiude il post, come gia' faceva)
        BackHandler(enabled = selectMode) {
            selectMode = false
            selected.clear()
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp)
            ) {
                // Header: account in alto a sinistra + chiudi
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            content.author.ifBlank { PlatformLabel(content.platform) },
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // v1.2.0 (richiesta di Ale): retry manuale del nome quando manca
                        if (content.author.isBlank()) {
                            TextButton(onClick = onRecoverName) {
                                Text("Recupera nome account", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(PlatformLabel(content.platform), style = MaterialTheme.typography.titleSmall)
                            TypeLabel(content.platform, content.contentType)
                            StatusBadge(content.status, content.viaExternal)
                            Text(
                                SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY).format(Date(content.createdAt)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, "Chiudi")
                    }
                }
                Spacer(Modifier.height(8.dp))

                if (content.caption.isNotBlank()) {
                    Text(
                        content.caption,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                }
                if (content.postedAt.isNotBlank()) LabeledText("Data del post", content.postedAt)
                if (content.likes > 0) LabeledText("Like", content.likes.toString())
                // FIX v1.1.32 (richiesta di Ale): con quale metodo e' stato
                // scaricato il post (nativo o sito di download) e cosa ha
                // fallito prima di riuscirci
                if (content.method.isNotBlank()) LabeledText("Scaricato con", methodLabel(content.method))
                if (content.failedMethods.isNotEmpty()) {
                    LabeledText("Metodi falliti", content.failedMethods.joinToString("\n"))
                }
                // v1.1.74 (richiesta di Ale: "voglio sapere se hai usato o no
                // il mio account per scaricare la roba"): riga esplicita nel
                // dettaglio del post
                LabeledText(
                    "Il tuo account",
                    if (content.accountUsed) "USATO per scaricare questo post" else "non usato (scaricato da anonimo)"
                )
                if (content.savedToGallery) LabeledText("In galleria", "sì")
                content.errorMessage?.let { LabeledText("Errore", it) }
                Spacer(Modifier.height(8.dp))

                // Barra azioni
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistChip(
                        onClick = {
                            selectMode = !selectMode
                            if (!selectMode) selected.clear()
                        },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.CheckBox, null, Modifier.size(16.dp))
                                Text(if (selectMode) " Fine selezione" else " Seleziona")
                            }
                        }
                    )
                    // v1.1.18: categorie/tag assegnabili al post
                    AssistChip(
                        onClick = { showCategories = true },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Label, null, Modifier.size(16.dp))
                                Text(
                                    if (content.categories.isEmpty()) " Categorie"
                                    else " ${content.categories.size} cat."
                                )
                            }
                        }
                    )
                    AssistChip(
                        onClick = { saveWithFolderQuestion(files) },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(16.dp))
                                Text(" Scarica tutto")
                            }
                        }
                    )
                    AssistChip(
                        onClick = onReload,
                        label = { Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp)) }
                    )
                    // v1.2.19 (richiesta di Ale): "Controlla aggiornamenti"
                    // sul profilo gia' salvato: ri-scan, i file gia' presenti
                    // non si riscaricano e la notifica dice quanti sono NUOVI
                    if (content.contentType == ContentType.PROFILE &&
                        content.status == ContentStatus.SAVED_LOCALLY
                    ) {
                        AssistChip(
                            onClick = onCheckUpdates,
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Filled.CloudDownload, null, Modifier.size(16.dp))
                                    Text(" Controlla aggiornamenti")
                                }
                            }
                        )
                    }
                    // FIX v1.1.23 (richiesta di Ale): pulsante con ETICHETTA
                    // per aprire il post nell'app corrispondente (Instagram,
                    // Threads, TikTok): prima era solo l'aeroplanino senza
                    // scritta e non si capiva cosa fosse
                    AssistChip(
                        onClick = onOpen,
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(16.dp))
                                Text(" Apri nell'app")
                            }
                        }
                    )
                    // v1.1.60 (richiesta di Ale): "Siti a mano" anche dal
                    // post aperto: WebView manuale che cattura i download
                    AssistChip(
                        onClick = {
                            context.startActivity(
                                Intent(context, ManualSiteActivity::class.java)
                                    .putExtra(ManualSiteActivity.EXTRA_RECORD_ID, content.id)
                            )
                        },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Public, null, Modifier.size(16.dp))
                                Text(" Siti a mano")
                            }
                        }
                    )
                    // v1.1.60 (richiesta di Ale): "aggiungi link clicca
                    // qui" anche dal post aperto
                    AddLinkLine { showAddLinks = true }
                    AssistChip(
                        onClick = { confirmDelete = true },
                        label = {
                            Icon(
                                Icons.Filled.Delete, null, Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    )
                }

                // Barra di selezione multipla
                if (selectMode) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Tocca i file da scaricare o da cancellare",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        val selectedCount = files.count { selected[it] == true }
                        Button(
                            onClick = {
                                val chosen = files.filter { selected[it] == true }
                                saveWithFolderQuestion(chosen)
                            },
                            enabled = selectedCount > 0
                        ) {
                            Text("Scarica ($selectedCount)")
                        }
                        // v1.1.36 (richiesta di Ale): cancella SOLO i file
                        // selezionati dal post (dall'archivio dell'app e, se
                        // conferma, anche dalle copie in Galleria/Download)
                        Button(
                            onClick = {
                                if (selectedCount == files.size) warnDeleteAllFiles = true
                                else if (content.savedToGallery || content.savedToDownloads) askGalleryCopies = true
                                else confirmDeleteFiles = true
                            },
                            enabled = selectedCount > 0
                        ) {
                            Text("Elimina ($selectedCount)", color = androidx.compose.ui.graphics.Color(0xFFEF4444))
                        }
                    }
                }
                if (warnDeleteAllFiles) {
                    AlertDialog(
                        onDismissRequest = { warnDeleteAllFiles = false },
                        title = { Text("Cancellare tutto il post?") },
                        text = {
                            Text(
                                "Hai selezionato TUTTI i ${files.size} file del post: cancellando anche l'ultimo, il post verra' eliminato dall'archivio" +
                                    (if (content.savedToGallery || content.savedToDownloads) " insieme alle copie salvate in Galleria." else ".")
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                warnDeleteAllFiles = false
                                onDeleteFiles(files.toList(), true)
                                selectMode = false
                                selected.clear()
                            }) { Text("Si', cancella tutto") }
                        },
                        dismissButton = {
                            Button(onClick = { warnDeleteAllFiles = false }) { Text("No") }
                        }
                    )
                }
                if (askGalleryCopies) {
                    AlertDialog(
                        onDismissRequest = { askGalleryCopies = false },
                        title = { Text("Cancellare anche le copie in Galleria?") },
                        text = {
                            Text(
                                "Questo post e' stato salvato anche sul telefono (Galleria/Download). " +
                                    "Vuoi cancellare le copie dei file selezionati anche da li'?"
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                askGalleryCopies = false
                                onDeleteFiles(files.filter { selected[it] == true }, true)
                                selectMode = false
                                selected.clear()
                            }) { Text("Si', anche Galleria") }
                        },
                        dismissButton = {
                            Button(onClick = {
                                askGalleryCopies = false
                                onDeleteFiles(files.filter { selected[it] == true }, false)
                                selectMode = false
                                selected.clear()
                            }) { Text("No, solo archivio") }
                        }
                    )
                }
                if (confirmDeleteFiles) {
                    AlertDialog(
                        onDismissRequest = { confirmDeleteFiles = false },
                        title = { Text("Cancellare i file selezionati?") },
                        text = {
                            Text(
                                "${files.count { selected[it] == true }} file verranno cancellati dall'archivio dell'app. " +
                                    "Il post resta con gli altri file."
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                confirmDeleteFiles = false
                                onDeleteFiles(files.filter { selected[it] == true }, false)
                                selectMode = false
                                selected.clear()
                            }) { Text("Si', cancella") }
                        },
                        dismissButton = {
                            Button(onClick = { confirmDeleteFiles = false }) { Text("No") }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))

                // Griglia dei media con miniature leggere
                if (files.isEmpty()) {
                    // v1.1.62 (richiesta di Ale: "tutto questo spazio inutile"):
                    // il post senza file lasciava mezzo schermo VUOTO. Ora lo
                    // spazio si riempie: motivo + bottoni grandi per riprovare
                    // subito, coi siti o coi siti a mano.
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Filled.PhotoLibrary,
                                null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(42.dp)
                            )
                            Text(
                                if (content.status == ContentStatus.ERROR)
                                    "Nessun file: il download non è riuscito."
                                else "Nessun file in archivio per questo post.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (content.status == ContentStatus.ERROR) {
                                Button(onClick = onReload) {
                                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                                    Text(" Riprova")
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { showSites = true }) {
                                        Icon(Icons.Filled.Language, null, Modifier.size(18.dp))
                                        Text(" Prova coi siti")
                                    }
                                    OutlinedButton(onClick = {
                                        context.startActivity(
                                            Intent(context, ManualSiteActivity::class.java)
                                                .putExtra(ManualSiteActivity.EXTRA_RECORD_ID, content.id)
                                        )
                                    }) {
                                        Icon(Icons.Filled.Public, null, Modifier.size(18.dp))
                                        Text(" Siti a mano")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // v1.2.19 (richiesta di Ale): divisione del profilo in
                    // Post/Storie/Evidenze/Profilo anche nel DETTAGLIO
                    if (content.contentType == ContentType.PROFILE) {
                        val sezioni = listOf("posts", "stories", "highlights", "profile")
                        val etichette = mapOf(
                            "posts" to "Post", "stories" to "Storie",
                            "highlights" to "Evidenze", "profile" to "Profilo"
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = profileSection == null,
                                onClick = { profileSection = null },
                                label = {
                                    Text("Tutti (" + files.size + ")", style = MaterialTheme.typography.labelSmall)
                                }
                            )
                            sezioni.forEach { sec ->
                                val n = files.count { it.contains("/" + sec + "/") }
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
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(gridFiles, key = { it }) { path ->
                            val thumb = File(thumbsDir, File(path).nameWithoutExtension + ".jpg")
                            MediaGridItem(
                                path = path,
                                thumbFile = if (thumb.exists()) thumb else File(path),
                                selectMode = selectMode,
                                isSelected = selected[path] == true,
                                onOpen = {
                                    viewerIndex = files.indexOf(path).coerceAtLeast(0)
                                    viewer = path
                                },
                                onToggle = { selected[path] = !(selected[path] ?: false) },
                                // FIX v1.1.21 (richiesta di Ale): tenere premuto
                                // su una foto/video fa partire la selezione
                                onLongPress = {
                                    if (!selectMode) selectMode = true
                                    selected[path] = true
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    // Visualizzatore in-app: foto a schermo intero o player video
    // v1.1.25: pulsanti Scarica e Chiudi dentro la foto grande (richiesta di Ale)
    // v1.1.26: swipe tra i file del post, swipe-down per chiudere, rotazione
    viewer?.let { _ ->
        MediaViewerDialog(
            paths = files,
            initialIndex = viewerIndex,
            onDismiss = { viewer = null },
            onDownload = { path -> onSaveToGallery(listOf(path), { }, null) },
            // v1.2.6: la foto 4K entra nel post anche dalla Cronologia
            // v1.2.12: SUBITO DOPO l'originale, come in Home
            onUpscaled = { originale, newPath -> onAddMediaPath(originale, newPath) }
        )
    }

    // v1.1.60 (richiesta di Ale): "aggiungi link clicca qui" dal post aperto
    if (showAddLinks) {
        AddLinksDialog(content, { showAddLinks = false })
    }
    // v1.1.62: "Prova coi siti" dal post aperto senza file
    if (showSites) {
        AddLinksDialog(content, { showSites = false }, sitesMode = true)
    }

    // Cancellazione: prima conferma, poi scelta file si/no
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Eliminare il post dalla cronologia?") },
            text = { Text("Poi scegli se cancellare anche i file originali.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; askFiles = true }) { Text("Elimina") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Annulla") }
            }
        )
    }
    if (askFiles) {
        AlertDialog(
            onDismissRequest = { askFiles = false },
            title = { Text("Cancellare anche i file?") },
            text = { Text("I file dell'archivio dell'app si cancellano sempre. Vuoi cancellare anche le copie salvate in Galleria sul telefono?") },
            confirmButton = {
                Column {
                    TextButton(onClick = { askFiles = false; onDelete(true) }) {
                        Text("Post + file (cancella anche le copie in Galleria)")
                    }
                    TextButton(onClick = { askFiles = false; onDelete(false) }) {
                        Text("Solo post (le copie in Galleria restano)")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { askFiles = false }) { Text("Annulla") }
            }
        )
    }

    // v1.1.18: salvare anche nella cartella della categoria sul telefono?
    if (askSaveFolder) {
        val firstCat = content.categories.firstOrNull().orEmpty()
        AlertDialog(
            onDismissRequest = { askSaveFolder = false },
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
                    askSaveFolder = false
                    doSave(pendingSavePaths.toList(), firstCat)
                }) { Text("Sì, cartella $firstCat") }
            },
            dismissButton = {
                TextButton(onClick = {
                    askSaveFolder = false
                    doSave(pendingSavePaths.toList(), null)
                }) { Text("No, normale") }
            }
        )
    }

    // v1.1.18: assegnazione categorie/tag (multiple)
    if (showCategories) {
        var chosen by remember { mutableStateOf(content.categories) }
        var newCat by remember { mutableStateOf("") }
        val options = (allCategories + chosen).distinct().sorted()
        AlertDialog(
            onDismissRequest = { showCategories = false },
            title = { Text("Categorie del post") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (options.isEmpty()) {
                        Text("Nessuna categoria: creane una qui sotto.")
                    }
                    options.forEach { cat ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Checkbox(
                                checked = chosen.contains(cat),
                                onCheckedChange = { checked ->
                                    chosen = if (checked) (chosen + cat).distinct() else chosen - cat
                                }
                            )
                            Text(cat, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    OutlinedTextField(
                        value = newCat,
                        onValueChange = { newCat = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Nuova categoria (es. Sfondi 4K)") },
                        singleLine = true
                    )
                    TextButton(
                        onClick = {
                            val clean = newCat.trim()
                            if (clean.isNotEmpty()) {
                                chosen = (chosen + clean).distinct()
                                newCat = ""
                            }
                        }
                    ) { Text("Aggiungi e assegna") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onSetCategories(chosen)
                    showCategories = false
                }) { Text("Fatto") }
            },
            dismissButton = {
                TextButton(onClick = { showCategories = false }) { Text("Annulla") }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridItem(
    path: String,
    thumbFile: File,
    selectMode: Boolean,
    isSelected: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onLongPress: () -> Unit = {}
) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true)
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(
                if (selectMode && isSelected)
                    Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
                else Modifier
            )
            .combinedClickable(
                onClick = { if (selectMode) onToggle() else onOpen() },
                onLongClick = onLongPress
            )
    ) {
        AsyncImage(
            model = thumbFile,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )
        if (isVideo) {
            Icon(
                Icons.Filled.PlayArrow, "Video",
                modifier = Modifier.size(36.dp).align(Alignment.Center),
                tint = Color.White
            )
        }
        if (selectMode) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = { onToggle() },
                modifier = Modifier.align(Alignment.TopEnd)
            )
        }
    }
}

/** FIX v1.1.32: etichetta leggibile per il metodo di scaricamento. */
private fun methodLabel(method: String): String = when {
    method == "nativo" -> "Estrazione nativa dell'app"
    method.startsWith("sito: ") -> "Sito di download: " + method.removePrefix("sito: ")
    else -> method
}

@Composable
private fun LabeledText(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * v1.1.41 (richiesta di Ale: "metti sulla destra una barretta che mi faccia
 * capire quanto sto scendendo e salendo"): barretta di scorrimento stile
 * lista rapida di Android. La LUNGHEZZA della barretta dice quanta lista si
 * vede rispetto al totale (20 caricati su 2000 = barretta corta), la
 * POSIZIONE dice a che punto della lista sono arrivato.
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
    // FIX v1.1.42 (sfogo di Ale, giustissimo): la barretta era calcolata
    // come CARICATI/totali: con la paginazione, piu' si scendeva piu' file
    // venivano caricati e la barretta si GONFIAVA invece di restare piccola;
    // e la posizione era primo/totali, che con tanti post non si muoveva di
    // un millimetro. Ora: dimensione = QUANTO SI VEDE a schermo rispetto al
    // totale (piccola e costante), posizione = primo visibile rispetto a
    // (totali - visibili), cosi' scende davvero mentre si scorre.
    val thumbFrac = (onScreen.toFloat() / total).coerceIn(0.08f, 1f)
    val denom = (total - onScreen).coerceAtLeast(1)
    val firstFrac = (first.index.toFloat() / denom).coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(14.dp)
            .onGloballyPositioned { trackH = it.size.height.toFloat() }
    ) {
        // binario fisso
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .width(3.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(2.dp))
        )
        // barretta mobile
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
