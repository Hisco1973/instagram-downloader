package com.socialgrab.app.ui.components

import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import java.io.File

/**
 * v1.1.25 (richieste di Ale):
 * - zoom con pizzico e doppio tap su foto E video
 * - pulsanti "Scarica" e "Chiudi" affiancati in basso (Scarica solo se onDownload != null)
 * - tap sulla foto a zoom 1 chiude il viewer
 */
@Composable
fun MediaViewerDialog(path: String, onDismiss: () -> Unit, onDownload: (() -> Unit)? = null) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true) ||
        path.endsWith(".mkv", true) || path.endsWith(".3gp", true)
    if (isVideo) {
        VideoPlayerDialog(path = path, onDismiss = onDismiss, onDownload = onDownload)
    } else {
        PhotoViewerDialog(path = path, onDismiss = onDismiss, onDownload = onDownload)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoViewerDialog(path: String, onDismiss: () -> Unit, onDownload: (() -> Unit)? = null) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler { onDismiss() }
        var scale by remember { mutableFloatStateOf(1f) }
        var offsetX by remember { mutableFloatStateOf(0f) }
        var offsetY by remember { mutableFloatStateOf(0f) }
        val transformState = rememberTransformableState { zoomChange, pan, _ ->
            val newScale = (scale * zoomChange).coerceIn(1f, 6f)
            if (newScale > 1f) {
                offsetX += pan.x
                offsetY += pan.y
            } else {
                offsetX = 0f
                offsetY = 0f
            }
            scale = newScale
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            // FIX v1.1.25: doppio tap = toggle zoom (richiesta di Ale)
                            if (scale > 1f) {
                                scale = 1f
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                scale = 2.5f
                            }
                        },
                        onTap = {
                            // tap semplice: chiude solo se non stiamo zoomando
                            if (scale <= 1f) onDismiss()
                        }
                    )
                }
                .transformable(transformState),
            contentAlignment = Alignment.Center
        ) {
            if (File(path).exists()) {
                AsyncImage(
                    model = File(path),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offsetX,
                            translationY = offsetY
                        )
                )
            } else {
                // v1.1.22: il file e' stato spostato/cancellato, niente schermo nero
                Text(
                    "File non trovato:\n$path",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
            ViewerButtons(Modifier.align(Alignment.BottomCenter), onDismiss, onDownload)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VideoPlayerDialog(path: String, onDismiss: () -> Unit, onDownload: (() -> Unit)? = null) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler { onDismiss() }
        var scale by remember { mutableFloatStateOf(1f) }
        var offsetX by remember { mutableFloatStateOf(0f) }
        var offsetY by remember { mutableFloatStateOf(0f) }
        val transformState = rememberTransformableState { zoomChange, pan, _ ->
            val newScale = (scale * zoomChange).coerceIn(1f, 6f)
            if (newScale > 1f) {
                offsetX += pan.x
                offsetY += pan.y
            } else {
                offsetX = 0f
                offsetY = 0f
            }
            scale = newScale
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            // FIX v1.1.25: doppio tap = toggle zoom anche sul video
                            if (scale > 1f) {
                                scale = 1f
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                scale = 2.5f
                            }
                        }
                    )
                }
                .transformable(transformState),
            contentAlignment = Alignment.Center
        ) {
            if (File(path).exists()) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offsetX,
                            translationY = offsetY
                        ),
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoPath(path)
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setOnPreparedListener { it.isLooping = true }
                            setOnCompletionListener { }
                            start()
                        }
                    }
                )
                DisposableEffect(path) {
                    onDispose { }
                }
            } else {
                Text(
                    "File non trovato:\n$path",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
            ViewerButtons(Modifier.align(Alignment.BottomCenter), onDismiss, onDownload)
        }
    }
}

/**
 * v1.1.25: barra pulsanti affiancati in basso al centro del viewer
 * (Scarica + Chiudi), come richiesta di Ale per la foto grande.
 * Il modifier con align(BottomCenter) lo passa il chiamante dentro il Box.
 */
@Composable
private fun ViewerButtons(modifier: Modifier = Modifier, onDismiss: () -> Unit, onDownload: (() -> Unit)?) {
    Row(
        modifier = modifier
            .padding(bottom = 28.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xAA000000)),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (onDownload != null) {
            TextButton(onClick = onDownload) {
                Icon(
                    Icons.Filled.Download,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = Color.White
                )
                Text("Scarica", color = Color.White)
            }
        }
        TextButton(onClick = onDismiss) {
            Icon(
                Icons.Filled.Close,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = Color.White
            )
            Text("Chiudi", color = Color.White)
        }
    }
}
