package com.socialgrab.app.ui.components

import android.app.Activity
import android.content.pm.ActivityInfo
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.TransformableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import java.io.File
import kotlin.math.abs

/**
 * v1.1.26 (richieste di Ale):
 * - SWIPE tra i file del post: il viewer riceve la LISTA dei file del post e
 *   scorre con il dito a destra/sinistra (come Instagram), da home, cronologia
 *   e categorie
 * - SWIPE-DOWN per chiudere: trascinando la foto/video verso il basso il
 *   viewer segue il dito e si chiude (come fa Instagram)
 * - ROTAZIONE: solo col viewer aperto l'app si gira col telefono (foto
 *   orizzontali e video a tutto schermo); il resto dell'app resta portrait
 * - zoom con pizzico e doppio tap su foto E video (v1.1.25)
 * - pulsanti "Scarica" e "Chiudi" affiancati in basso
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaViewerDialog(
    paths: List<String>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)? = null
) {
    if (paths.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler { onDismiss() }

        // FIX v1.1.26 (richiesta di Ale): solo col viewer aperto la rotazione
        // e' libera (FULL_SENSOR), cosi' le foto orizzontali e i video si
        // vedono a tutto schermo girando il telefono. Alla chiusura si torna
        // all'orientamento originale (portrait).
        val context = LocalContext.current
        DisposableEffect(Unit) {
            val activity = context as? Activity
            val original = activity?.requestedOrientation
                ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            onDispose {
                activity?.requestedOrientation =
                    if (original == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        original
                    }
            }
        }

        val pagerState = rememberPagerState(
            initialPage = initialIndex.coerceIn(0, paths.size - 1)
        ) { paths.size }

        // Zoom dello stato corrente: si azzera quando si cambia file
        var scale by remember(pagerState.currentPage) { mutableFloatStateOf(1f) }
        var offsetX by remember(pagerState.currentPage) { mutableFloatStateOf(0f) }
        var offsetY by remember(pagerState.currentPage) { mutableFloatStateOf(0f) }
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

        // Trascinamento verso il basso per chiudere (swipe-down dismiss)
        var dismissDrag by remember { mutableFloatStateOf(0f) }
        var dismissAlpha by remember { mutableFloatStateOf(1f) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .graphicsLayer {
                    translationY = dismissDrag
                    alpha = dismissAlpha
                }
                .pointerInput(paths) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var dragY = 0f
                        var dragX = 0f
                        var isVertical = false
                        var released = false
                        while (true) {
                            val event = awaitPointerEvent()
                            // due dita = pizzico: lo lascia al transformable
                            if (event.changes.size > 1) break
                            val change = event.changes.firstOrNull() ?: break
                            val delta = change.positionChange()
                            dragY += delta.y
                            dragX += delta.x
                            // swipe verso il basso deciso: solo se non stiamo
                            // zoomando e il movimento e' verticale
                            if (!isVertical && scale <= 1f &&
                                dragY > 20.dp.toPx() && abs(dragY) > abs(dragX)
                            ) {
                                isVertical = true
                            }
                            if (!change.pressed) {
                                released = true
                                break
                            }
                            if (isVertical) {
                                dismissDrag = dragY.coerceAtLeast(0f)
                                dismissAlpha = (1f - dismissDrag / 700f).coerceIn(0.25f, 1f)
                                change.consume()
                            }
                        }
                        if (isVertical && released && dismissDrag > 140.dp.toPx()) {
                            onDismiss()
                        } else {
                            dismissDrag = 0f
                            dismissAlpha = 1f
                        }
                    }
                }
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                ViewerPage(
                    path = paths[page],
                    scale = scale,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    transformState = transformState,
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            scale = 2.5f
                        }
                    },
                    onTapClose = {
                        // tap semplice sulla FOTO a zoom 1 chiude il viewer
                        if (scale <= 1f) onDismiss()
                    }
                )
            }

            // contatore file del post (es. "2/5")
            if (paths.size > 1) {
                Text(
                    "${pagerState.currentPage + 1}/${paths.size}",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 40.dp)
                )
            }

            ViewerButtons(
                Modifier.align(Alignment.BottomCenter),
                onDismiss,
                onDownload?.let { cb -> { cb(paths[pagerState.currentPage]) } }
            )
        }
    }
}

/**
 * Una pagina del viewer: foto zoomabile o video. Il tap chiude solo per le
 * foto (sul video il tap serve al MediaController), il doppio tap zooma.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ViewerPage(
    path: String,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    transformState: TransformableState,
    onDoubleTap: () -> Unit,
    onTapClose: () -> Unit
) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true) ||
        path.endsWith(".mkv", true) || path.endsWith(".3gp", true)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(path) {
                detectTapGestures(
                    onDoubleTap = { onDoubleTap() },
                    onTap = { if (!isVideo) onTapClose() }
                )
            }
            .transformable(transformState),
        contentAlignment = Alignment.Center
    ) {
        if (!File(path).exists()) {
            // v1.1.22: il file e' stato spostato/cancellato, niente schermo nero
            Text(
                "File non trovato:\n$path",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp)
            )
        } else if (isVideo) {
            var videoRef by remember(path) { mutableStateOf<VideoView?>(null) }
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
                    }.also { videoRef = it }
                }
            )
            // FIX v1.1.26: quando la pagina esce dallo schermo (swipe o
            // chiusura) il video si FERMA, non continua a girare in sottofondo
            DisposableEffect(path) {
                onDispose { runCatching { videoRef?.stopPlayback() } }
            }
        } else {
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
