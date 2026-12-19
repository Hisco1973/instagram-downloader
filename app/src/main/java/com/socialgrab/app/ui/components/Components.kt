package com.socialgrab.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform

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
        ContentType.CAROUSEL, ContentType.ALBUM -> Icons.Filled.Collections
        else -> Icons.Filled.PhotoLibrary
    }
    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.secondary)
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

@Composable
fun MediaThumbnails(
    content: ContentEntity,
    onOpenFile: (String) -> Unit,
    onSaveSingle: (String) -> Unit
) {
    val files = content.localPaths
        .filter { !it.endsWith("metadata.txt") }
        .map { java.io.File(it) }
        .filter { it.exists() }
    if (files.isEmpty()) return
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(files) { file ->
            val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
            val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = { onOpenFile(file.absolutePath) })
            ) {
                if (isVideo) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Videocam, null,
                            Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary
                        )
                    }
                } else {
                    AsyncImage(
                        model = file,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                androidx.compose.material3.IconButton(
                    onClick = { onSaveSingle(file.absolutePath) },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(22.dp)
                        .background(
                            androidx.compose.ui.graphics.Color(0xAA000000),
                            RoundedCornerShape(11.dp)
                        )
                ) {
                    Icon(
                        Icons.Filled.Download, "Salva in galleria",
                        Modifier.size(13.dp), tint = androidx.compose.ui.graphics.Color.White
                    )
                }
            }
        }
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
    onSaveGallery: () -> Unit,
    onSaveDownloads: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onRetryExternal: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        TextButton(
            onClick = onSaveGallery,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
        ) {
            Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(15.dp))
            Text(" Galleria", style = MaterialTheme.typography.labelMedium)
        }
        TextButton(
            onClick = onSaveDownloads,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
        ) {
            Icon(Icons.Filled.Download, null, Modifier.size(15.dp))
            Text(" Download", style = MaterialTheme.typography.labelMedium)
        }
        if (onRetryExternal != null) {
            TextButton(
                onClick = onRetryExternal,
                modifier = Modifier.height(34.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) {
                Icon(Icons.Filled.ErrorOutline, null, Modifier.size(15.dp))
                Text(" Servizio esterno", style = MaterialTheme.typography.labelMedium)
            }
        }
        TextButton(
            onClick = onOpen,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(15.dp))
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
