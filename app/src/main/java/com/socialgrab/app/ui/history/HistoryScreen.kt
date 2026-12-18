package com.socialgrab.app.ui.history

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform
import com.socialgrab.app.ui.components.EmptyState
import com.socialgrab.app.ui.components.PlatformLabel
import com.socialgrab.app.ui.components.StatusBadge
import com.socialgrab.app.ui.components.TypeIcon
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen() {
    val viewModel: HistoryViewModel = viewModel { HistoryViewModel() }
    val contents by viewModel.contents.collectAsState()
    val filters by viewModel.filters.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    var showClearDialog by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<ContentEntity?>(null) }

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
                placeholder = { Text("Cerca per link o autore") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp)
            )
            Spacer(Modifier.height(8.dp))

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
            }
            Spacer(Modifier.height(8.dp))

            if (contents.isEmpty()) {
                EmptyState("Nessun contenuto in cronologia con questi filtri.")
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(contents, key = { it.id }) { content ->
                        HistoryCard(content, onClick = { detail = content })
                    }
                    item { Spacer(Modifier.height(16.dp)) }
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

    detail?.let { content ->
        DetailDialog(
            content = content,
            onDismiss = { detail = null },
            onOpen = { context.startActivity(Intent(Intent.ACTION_VIEW, content.originalUrl.toUri())) },
            onReload = {
                viewModel.reload(content)
                detail = null
            },
            onDelete = {
                viewModel.delete(content)
                detail = null
            }
        )
    }
}

@Composable
private fun HistoryCard(content: ContentEntity, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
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
                val thumb = content.thumbnailPath
                if (thumb != null && File(thumb).exists()) {
                    AsyncImage(model = File(thumb), contentDescription = null, modifier = Modifier.size(56.dp))
                } else {
                    TypeIcon(content.contentType)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(PlatformLabel(content.platform), style = MaterialTheme.typography.titleSmall)
                    StatusBadge(content.status, content.viaExternal)
                }
                Text(
                    SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY).format(Date(content.createdAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    content.originalUrl,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (content.savedToGallery) {
                Icon(Icons.Filled.PhotoLibrary, "Salvato in galleria", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun DetailDialog(
    content: ContentEntity,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onReload: () -> Unit,
    onDelete: () -> Unit
) {
    var confirmDelete by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${PlatformLabel(content.platform)} · ${typeLabel(content.contentType)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val thumb = content.thumbnailPath
                if (thumb != null && File(thumb).exists()) {
                    AsyncImage(
                        model = File(thumb),
                        contentDescription = null,
                        modifier = Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp))
                    )
                }
                LabeledText("Autore", content.author.ifBlank { "-" })
                LabeledText("Data del post", content.postedAt.ifBlank { "-" })
                LabeledText("Like", content.likes.toString())
                LabeledText("In galleria", if (content.savedToGallery) "sì" else "no")
                LabeledText("In Download", if (content.savedToDownloads) "sì" else "no")
                LabeledText("Via servizio esterno", if (content.viaExternal) "sì" else "no")
                LabeledText("Didascalia", content.caption.ifBlank { "-" })
                content.errorMessage?.let { LabeledText("Errore", it) }
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AssistChip(onClick = onOpen, label = { Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(16.dp)) })
                Spacer(Modifier.width(6.dp))
                AssistChip(onClick = onReload, label = { Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp)) })
                Spacer(Modifier.width(6.dp))
                AssistChip(onClick = { confirmDelete = true }, label = {
                    Icon(Icons.Filled.Delete, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                })
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Chiudi") }
        }
    )
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Eliminare il contenuto?") },
            text = { Text("Verranno rimossi i media in archivio locale e la voce dalla cronologia.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Elimina") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Annulla") }
            }
        )
    }
}

@Composable
private fun LabeledText(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun typeLabel(contentType: ContentType): String = when (contentType) {
    ContentType.PHOTO -> "Foto"
    ContentType.VIDEO -> "Video"
    ContentType.CAROUSEL -> "Carosello"
    ContentType.STORY -> "Storia"
    ContentType.ALBUM -> "Album"
    ContentType.UNKNOWN -> "Contenuto"
}
