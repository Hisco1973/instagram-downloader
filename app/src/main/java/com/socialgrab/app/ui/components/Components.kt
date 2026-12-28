package com.socialgrab.app.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import coil.compose.AsyncImage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Star
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform
import com.socialgrab.app.download.AddFilesHelper
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
fun GradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(
                Brush.horizontalGradient(
                    listOf(Color(0xFF7C3AED), Color(0xFF06B6D4))
                )
            )
    ) {
        Text(text, color = Color.White, textAlign = TextAlign.Center)
    }
}

@Composable
fun PlatformLabel(platform: Platform): String = when (platform) {
    Platform.INSTAGRAM -> "Instagram"
    Platform.THREADS -> "Threads"
    Platform.TIKTOK -> "TikTok"
    Platform.UNKNOWN -> "Sconosciuta"
}

@Composable
fun TypeIcon(contentType: ContentType) {
    val icon = when (contentType) {
        ContentType.VIDEO -> Icons.Filled.Videocam
        ContentType.STORY -> Icons.Filled.CloudDownload
        ContentType.HIGHLIGHT -> Icons.Filled.Star
        ContentType.CAROUSEL, ContentType.ALBUM -> Icons.Filled.Collections
        else -> Icons.Filled.PhotoLibrary
    }
    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.secondary)
}

/**
 * FIX v1.1.31 (richiesta di Ale): etichetta del TIPO di contenuto accanto
 * al nome dell'account: Post, Storia, Evidenza, Reel, Carosello, Album.
 * Il tipo e' gia' salvato nel database per ogni download, quindi il badge
 * esce anche per i download vecchi.
 */
@Composable
fun TypeLabel(platform: Platform, contentType: ContentType) {
    val label = when (contentType) {
        ContentType.PHOTO -> "Post"
        ContentType.VIDEO -> if (platform == Platform.INSTAGRAM) "Reel" else "Video"
        ContentType.CAROUSEL -> "Carosello"
        ContentType.STORY -> "Storia"
        ContentType.HIGHLIGHT -> "Evidenza"
        ContentType.ALBUM -> "Album"
        ContentType.PROFILE -> "Profilo"
        ContentType.UNKNOWN -> "Contenuto"
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

@Composable
fun StatusBadge(status: ContentStatus, viaExternal: Boolean) {
    val (label, color) = when (status) {
        ContentStatus.QUEUED -> "In coda" to Color(0xFF9E9EA8)
        ContentStatus.EXTRACTING -> "Estrazione..." to Color(0xFF06B6D4)
        ContentStatus.DOWNLOADING -> "Download..." to Color(0xFF06B6D4)
        ContentStatus.SAVED_LOCALLY ->
            if (viaExternal) "Archivio (via servizio esterno)" to Color(0xFF22C55E)
            else "In archivio" to Color(0xFF22C55E)
        ContentStatus.ERROR -> "Errore" to Color(0xFFEF4444)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.15f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaThumbnails(
    content: ContentEntity,
    onOpenFile: (List<String>, Int) -> Unit,
    onSaveSingle: (String) -> Unit,
    onDeleteFiles: ((paths: List<String>, deleteGallery: Boolean) -> Unit)? = null,
    // v1.1.73 (richiesta di Ale): sezione del profilo da mostrare (posts/
    // stories/highlights/profile), null = tutti i file del riquadro
    sectionFilter: String? = null
) {
    val context = LocalContext.current
    val files = content.localPaths
        .filter { !it.endsWith("metadata.txt") }
        .filter { sectionFilter == null || it.contains("/" + sectionFilter + "/") }
        .map { java.io.File(it) }
        .filter { it.exists() }
    if (files.isEmpty()) return
    // FIX v1.1.26 (richiesta di Ale): il viewer riceve TUTTI i file del post
    // cosi' dentro si scorre col dito tra le foto/i video dello stesso post
    val allPaths = files.map { it.absolutePath }

    // v1.1.36 (richiesta di Ale): selezione dei FILE SINGOLI del post. Tenendo
    // PREMUTO su una miniatura partono le spunte; il cestino cancella SOLO i
    // file scelti dall'archivio dell'app (e, se Ale conferma, anche le copie
    // in Galleria/Download). Se li seleziona TUTTI, l'avviso dice che il post
    // verra' eliminato dall'archivio.
    var fileSelect by remember { mutableStateOf(false) }
    val fileSelected = remember { mutableStateMapOf<String, Boolean>() }
    var askDeleteFiles by remember { mutableStateOf(false) }
    var askGalleryCopies by remember { mutableStateOf(false) }
    var warnDeleteAll by remember { mutableStateOf(false) }
    val chosen: () -> List<String> = { allPaths.filter { fileSelected[it] == true } }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fileSelect) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${fileSelected.count { it.value }} file selezionati",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row {
                    IconButton(onClick = {
                        val picked = chosen()
                        if (picked.isEmpty() || onDeleteFiles == null) return@IconButton
                        if (picked.size == files.size) warnDeleteAll = true
                        else if (content.savedToGallery || content.savedToDownloads) askGalleryCopies = true
                        else askDeleteFiles = true
                    }) {
                        Icon(Icons.Filled.Delete, "Elimina file selezionati", tint = Color(0xFFEF4444))
                    }
                    IconButton(onClick = {
                        fileSelect = false
                        fileSelected.clear()
                    }) {
                        Icon(Icons.Filled.Close, "Fine selezione", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            itemsIndexed(files) { index, file ->
                val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
                // FIX v1.1.25: per i video mostro la miniatura leggera generata dal
                // worker (thumbs/{recordId}/{nome}.jpg) invece della sola icona
                val videoThumb = if (isVideo) {
                    val thumbsDir = java.io.File(java.io.File(context.filesDir, "thumbs"), content.id.toString())
                    val candidate = java.io.File(thumbsDir, file.nameWithoutExtension + ".jpg")
                    if (candidate.exists()) candidate else null
                } else null
                val path = file.absolutePath
                val picked = fileSelected[path] == true
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        // v1.1.25: tap sulla thumb apre il viewer
                        // v1.1.36: tenendo premuto si seleziona il FILE singolo
                        .combinedClickable(
                            onClick = {
                                if (fileSelect) {
                                    fileSelected[path] = !picked
                                } else {
                                    onOpenFile(allPaths, index)
                                }
                            },
                            onLongClick = {
                                if (onDeleteFiles != null) {
                                    fileSelect = true
                                    fileSelected[path] = true
                                }
                            }
                        )
                ) {
                    when {
                        videoThumb != null -> {
                            AsyncImage(
                                model = videoThumb,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize()
                            )
                            Icon(
                                Icons.Filled.PlayArrow, null,
                                Modifier.align(Alignment.Center).size(22.dp),
                                tint = Color.White.copy(alpha = 0.9f)
                            )
                        }
                        isVideo -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Filled.Videocam, null,
                                    Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        else -> {
                            AsyncImage(
                                model = file,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    if (picked) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color(0x667C3AED))
                        )
                        Icon(
                            Icons.Filled.CheckCircle, null,
                            Modifier.align(Alignment.Center).size(22.dp),
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }

    if (warnDeleteAll) {
        AlertDialog(
            onDismissRequest = { warnDeleteAll = false },
            title = { Text("Cancellare tutto il post?") },
            text = {
                Text(
                    "Hai selezionato TUTTI i ${files.size} file del post: cancellando anche l'ultimo, il post verra' eliminato dall'archivio" +
                        (if (content.savedToGallery || content.savedToDownloads) " insieme alle copie salvate in Galleria." else ".")
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    warnDeleteAll = false
                    onDeleteFiles?.invoke(allPaths, true)
                    fileSelect = false
                    fileSelected.clear()
                }) { Text("Si', cancella tutto", color = Color(0xFFEF4444)) }
            },
            dismissButton = {
                TextButton(onClick = { warnDeleteAll = false }) { Text("No") }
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
                        "Vuoi cancellare le copie dei ${chosen().size} file selezionati anche da li'?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askGalleryCopies = false
                    onDeleteFiles?.invoke(chosen(), true)
                    fileSelect = false
                    fileSelected.clear()
                }) { Text("Si', anche Galleria") }
            },
            dismissButton = {
                TextButton(onClick = {
                    askGalleryCopies = false
                    onDeleteFiles?.invoke(chosen(), false)
                    fileSelect = false
                    fileSelected.clear()
                }) { Text("No, solo archivio") }
            }
        )
    }
    if (askDeleteFiles) {
        AlertDialog(
            onDismissRequest = { askDeleteFiles = false },
            title = { Text("Cancellare i file selezionati?") },
            text = {
                Text(
                    "${chosen().size} file verranno cancellati dall'archivio dell'app. " +
                        "Il post resta in archivio con gli altri file."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askDeleteFiles = false
                    onDeleteFiles?.invoke(chosen(), false)
                    fileSelect = false
                    fileSelected.clear()
                }) { Text("Si', cancella", color = Color(0xFFEF4444)) }
            },
            dismissButton = {
                TextButton(onClick = { askDeleteFiles = false }) { Text("No") }
            }
        )
    }
}

@Composable
fun EmptyState(message: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(Icons.Filled.History, contentDescription = null, tint = Color(0xFF9E9EA8), modifier = Modifier.size(48.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = Color(0xFF9E9EA8), textAlign = TextAlign.Center)
    }
}

@Composable
fun ContentCardActions(
    content: ContentEntity,
    onDownload: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onRetry: (() -> Unit)? = null,
    onSites: (() -> Unit)? = null,
    onManual: (() -> Unit)? = null
) {
    val isError = content.status == ContentStatus.ERROR
    Row(
        // v1.1.25: scrollabile per non troncare i pulsanti su schermi stretti
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        // FIX v1.1.26 (richiesta di Ale): nei riquadri in ERRORE il download
        // e' inutile (non e' stato scaricato nulla): al suo posto c'e'
        // RIPROVA che rilancia il download nello stesso riquadro
        if (isError) {
            if (onRetry != null) {
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.height(34.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                ) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(15.dp))
                    Text(" Riprova", style = MaterialTheme.typography.labelMedium)
                }
            }
        } else {
            // FIX v1.1.27 (richiesta di Ale: le foto uscivano DUE volte in
            // galleria perche' "Galleria" salvava in Pictures e "Download"
            // salvava in Download/SocialGrab, che la galleria del telefono
            // indicizza pure): UN SOLO pulsante Download che salva le foto
            // in Immagini/SocialGrab e i video in Video/SocialGrab. La
            // cartella Download/SocialGrab resta SOLO per log e crash.
            TextButton(
                onClick = onDownload,
                modifier = Modifier.height(34.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) {
                Icon(Icons.Filled.Download, null, Modifier.size(15.dp))
                Text(" Download", style = MaterialTheme.typography.labelMedium)
            }
        }
        // v1.1.53 (direttiva di Ale): pulsantino "Prova coi siti" in OGNI
        // riquadro (anche i post gia' in archivio): lancia i siti di
        // download direttamente su quel post e aggiunge qui i file trovati
        if (onSites != null) {
            TextButton(
                onClick = onSites,
                modifier = Modifier.height(34.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Icon(Icons.Filled.Language, null, Modifier.size(15.dp))
                Text(" Prova coi siti", style = MaterialTheme.typography.labelMedium)
            }
        }
        // v1.1.57 (direttiva di Ale): "Siti a mano" accanto a "Prova coi
        // siti": apre la lista dei siti di download, Ale sceglie il sito e
        // usa la WebView DENTRO l'app col link gia' copiato negli appunti:
        // ogni file che scarica dalla pagina finisce nel post da solo
        if (onManual != null) {
            TextButton(
                onClick = onManual,
                modifier = Modifier.height(34.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Icon(Icons.Filled.OpenInBrowser, null, Modifier.size(15.dp))
                Text(" Siti a mano", style = MaterialTheme.typography.labelMedium)
            }
        }
        TextButton(
            onClick = onOpen,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(15.dp))
            // v1.1.25: etichetta esplicita (prima solo l'icona, Ale non la trovava)
            Text(" Apri nell'app", style = MaterialTheme.typography.labelMedium)
        }
        TextButton(
            onClick = onDelete,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Icon(Icons.Filled.Delete, null, Modifier.size(15.dp), tint = Color(0xFFEF4444))
        }
    }
}


/**
 * v1.1.50 (richiesta di Ale): dialog condiviso per aggiungere dei post a
 * una categoria: elenco delle categorie esistenti (tap = scegli) + campo
 * per crearne una nuova al volo. Usato dal pulsante categoria della barra
 * di selezione multipla in Home e in Cronologia.
 */
@Composable
fun CategoryPickerDialog(
    categories: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var newCat by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aggiungi alla categoria") },
        text = {
            Column {
                if (categories.isEmpty()) {
                    Text(
                        "Nessuna categoria ancora: scrivine una nuova qui sotto.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(categories) { cat ->
                            androidx.compose.material3.Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onPick(cat) },
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    cat,
                                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "oppure creane una nuova:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(6.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = newCat,
                    onValueChange = { newCat = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("es. Meme") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onPick(newCat.trim()) },
                enabled = newCat.isNotBlank()
            ) { Text("Crea e aggiungi") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annulla") }
        }
    )
}

/**
 * v1.1.52 (richiesta di Ale): scritta VERAMENTE piccola nel riquadro,
 * "aggiungi link clicca qui", e cliccabile SOLO la parola "qui".
 */
@Composable
fun AddLinkLine(onClick: () -> Unit) {
    val linkColor = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onSurfaceVariant
    val annotated = buildAnnotatedString {
        append("aggiungi link clicca ")
        pushStringAnnotation("qui", "qui")
        withStyle(
            SpanStyle(
                color = linkColor,
                textDecoration = TextDecoration.Underline,
                fontWeight = FontWeight.SemiBold
            )
        ) {
            append("qui")
        }
        pop()
    }
    ClickableText(
        text = annotated,
        style = MaterialTheme.typography.labelSmall.copy(color = textColor),
        onClick = { offset ->
            annotated.getStringAnnotations("qui", offset, offset).firstOrNull()?.let { onClick() }
        }
    )
}

/**
 * v1.1.52 (richiesta di Ale): dialog per incollare i link da aggiungere a un
 * post esistente. Accetta piu' link (uno per riga): file diretti (anche .webp)
 * o link di post/reel/storie interi. Alla fine mostra il RESOCONTO PER LINK:
 * quali sono riusciti (e quanti file hanno portato) e quali sono falliti e
 * perche'.
 */
@Composable
fun AddLinksDialog(content: ContentEntity, onDismiss: () -> Unit, sitesMode: Boolean = false) {
    var input by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<List<AddFilesHelper.LinkResult>>(emptyList()) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(if (sitesMode) "Prova coi siti di download" else if (report.isEmpty()) "Aggiungi file al post" else "Resoconto") },
        text = {
            if (report.isEmpty()) {
                Column {
                    Text(
                        if (sitesMode)
                            "Lancio i siti di download (storysaver.net, snapgram.io, saveclip.app) sul link originale di questo post: tutti i file che trovano finiscono in questo riquadro."
                        else
                            "Incolla i link (uno per riga). Valgono i file diretti (anche .webp) e i link di post, reel e storie interi: tutti i file finiscono in questo riquadro. Attenzione: i link del CDN scadono, incollali freschi.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    if (!sitesMode) OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                        placeholder = { Text("https://...", style = MaterialTheme.typography.bodySmall) },
                        textStyle = MaterialTheme.typography.bodySmall
                    )
                    if (running) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            progress,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(report.size) { i ->
                        val r = report[i]
                        Text(
                            text = (if (r.ok) "OK  " else "FALLITO  ") + r.url.take(70) +
                                (if (r.ok) "  (+${r.filesAdded} file)" else "\n${r.error ?: "?"}"),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (r.ok) Color(0xFF16A34A) else Color(0xFFEF4444),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (report.isEmpty()) {
                if (sitesMode) {
                    TextButton(
                        enabled = !running,
                        onClick = {
                            running = true
                            scope.launch(Dispatchers.IO) {
                                val res = AddFilesHelper.addFromSites(context, content.id) { p ->
                                    progress = p
                                }
                                report = listOf(res)
                                running = false
                            }
                        }
                    ) { Text(if (running) "Sto provando..." else "Prova i siti adesso") }
                } else {
                    TextButton(
                        enabled = !running && input.isNotBlank(),
                        onClick = {
                            val urls = input.split('\n', ',', ' ')
                                .map { it.trim() }
                                .filter { it.startsWith("http://") || it.startsWith("https://") }
                                .distinct()
                            if (urls.isEmpty()) return@TextButton
                            running = true
                            scope.launch(Dispatchers.IO) {
                                val res = AddFilesHelper.addFiles(context, content.id, urls) { p ->
                                    progress = p
                                }
                                report = res
                                running = false
                            }
                        }
                    ) { Text(if (running) "Sto scaricando..." else "Scarica e aggiungi al post") }
                }
            } else {
                TextButton(onClick = onDismiss) { Text("Chiudi") }
            }
        }
    )
}
