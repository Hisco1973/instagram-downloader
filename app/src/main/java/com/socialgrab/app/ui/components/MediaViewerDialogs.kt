package com.socialgrab.app.ui.components

import android.app.Activity
import android.content.pm.ActivityInfo
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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
 * - pulsanti "Scarica" e "Chiudi" affiancati in basso
 *
 * FIX v1.1.27 (richiesta di Ale: lo swipe era "ortopedico", serviva un
 * microzoom a due dita prima che il pager scorresse): la colpa era di
 * Modifier.transformable, che consumava ANCHE i drag a un dito con zoom a 1:
 * il HorizontalPager non riceveva mai il gesto e non scorreva. Ora il gesto
 * e' custom:
 * - 2 dita = pizzico: zoom + spostamento del centroide (consuma)
 * - 1 dito con zoom > 1 = sposta la foto zoomata (consuma)
 * - 1 dito a zoom 1 = NON consuma: il pager scorre subito, UN dito solo
 * Il doppio tap per lo zoom resta (richiesta esplicita di Ale).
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
            // FIX v1.1.42 (richiesta di Ale: la rotazione non partiva MAI):
            // dentro un Dialog LocalContext e' un ContextThemeWrapper, NON
            // l'Activity: il cast diretto tornava null e la rotazione non
            // veniva mai attivata. Si scarta il wrapper fino all'Activity.
            var activity: Activity? = context as? Activity
            var ctx: android.content.Context = context
            while (activity == null && ctx is android.content.ContextWrapper) {
                ctx = ctx.baseContext
                activity = ctx as? Activity
            }
            val original = activity?.requestedOrientation
                ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            // FIX v1.1.63 (richiesta di Ale): il file ruota SOLO se nel
            // telefono il ruota-schermo e' ATTIVO nelle impostazioni di
            // Android; se e' disattivato la foto o il video non gira.
            val autoRotate = runCatching {
                android.provider.Settings.System.getInt(
                    context.contentResolver,
                    android.provider.Settings.System.ACCELEROMETER_ROTATION,
                    0
                ) == 1
            }.getOrDefault(false)
            if (autoRotate) {
                activity?.requestedOrientation =
                    ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            }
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

        // FIX v1.1.27: gli stati dello zoom sono STABILI (remember senza
        // chiavi) e si azzerano con un LaunchedEffect quando cambia pagina.
        // Prima erano remember(pagerState.currentPage): a ogni pagina nasceva
        // uno stato NUOVO e i gesti, che catturano lo stato della composizione
        // in cui sono partiti, scrivevano su quello ORFANO (zoom che "non
        // attacca" dopo il primo swipe). Con stati stabili ogni lambda legge e
        // scrive sempre lo stato vivo.
        var scale by remember { mutableFloatStateOf(1f) }
        var offsetX by remember { mutableFloatStateOf(0f) }
        var offsetY by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(pagerState.currentPage) {
            scale = 1f
            offsetX = 0f
            offsetY = 0f
        }

        // Lambda di gesto: catturano gli stati STABILI sopra, quindi vedono
        // sempre il valore attuale anche se il blocco pointerInput e' partito
        // molte ricomposizioni prima.
        // FIX v1.1.63 (richieste di Ale): lo zoom va SUL PUNTO dove
        // stanno le dita (pizzico) o dove si fa il doppio tap, NON sul
        // centro; la foto/video resta sempre incollata ai bordi del
        // telefono (clampOffset); pizzico alzato da 6x a 8x; doppio tap 2x.
        val onZoom: (Float, Offset, Offset, IntSize) -> Unit = { zoomChange, pan, centroid, page ->
            val oldScale = scale
            val newScale = (scale * zoomChange).coerceIn(1f, 8f)
            if (newScale > 1f) {
                // il punto tra le dita resta sotto le dita
                val d = centroid - Offset(page.width / 2f, page.height / 2f)
                val ratio = newScale / oldScale
                val nx = d.x - (d.x - offsetX) * ratio + pan.x
                val ny = d.y - (d.y - offsetY) * ratio + pan.y
                val cl = clampOffset(newScale, nx, ny, page)
                offsetX = cl.x
                offsetY = cl.y
            } else {
                offsetX = 0f
                offsetY = 0f
            }
            scale = newScale
        }
        val onOneFinger: (Offset, IntSize) -> Boolean = { delta, page ->
            if (scale > 1f) {
                val cl = clampOffset(scale, offsetX + delta.x, offsetY + delta.y, page)
                offsetX = cl.x
                offsetY = cl.y
                true
            } else {
                false
            }
        }
        val onDoubleTap: (Offset, IntSize) -> Unit = { tap, page ->
            if (scale > 1f) {
                scale = 1f
                offsetX = 0f
                offsetY = 0f
            } else {
                // doppio tap: zoom 2x SUL PUNTO tappato (non al centro)
                val newScale = 2f
                val d = tap - Offset(page.width / 2f, page.height / 2f)
                val cl = clampOffset(newScale, d.x - d.x * newScale, d.y - d.y * newScale, page)
                scale = newScale
                offsetX = cl.x
                offsetY = cl.y
            }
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
                            // due dita = pizzico: lo lascia al gesto zoom
                            if (event.changes.size > 1) break
                            val change = event.changes.firstOrNull() ?: break
                            // FIX v1.1.28 (richiesta di Ale: il trascinamento
                            // verso il basso non chiudeva): si legge lo
                            // spostamento IGNORANDO i consumi, perche' se il
                            // dito non scende perfettamente dritto il pager
                            // consuma l'evento e il trascinamento "spariva"
                            val delta = change.positionChangeIgnoreConsumed()
                            dragY += delta.y
                            dragX += delta.x
                            // swipe verso il basso deciso: solo se non stiamo
                            // zoomando e il movimento e' verticale
                            // FIX v1.1.30 (Ale: trascinare la foto SOPRA
                            // deve chiudere come verso il basso): il gesto
                            // scatta in ENTRAMBE le direzioni verticali
                            if (!isVertical && scale <= 1f &&
                                abs(dragY) > 20.dp.toPx() && abs(dragY) > abs(dragX)
                            ) {
                                isVertical = true
                            }
                            if (!change.pressed) {
                                released = true
                                break
                            }
                            if (isVertical) {
                                dismissDrag = dragY
                                dismissAlpha = (1f - abs(dismissDrag) / 700f).coerceIn(0.25f, 1f)
                                // consuma TUTTI i cambiamenti: il pager si
                                // ferma e la foto segue solo il dito
                                event.changes.forEach { it.consume() }
                            }
                        }
                        if (isVertical && released && abs(dismissDrag) > 120.dp.toPx()) {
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
                    onZoom = onZoom,
                    onOneFinger = onOneFinger,
                    onDoubleTap = onDoubleTap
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
 * foto (sul video il tap serve al MediaController), il doppio tap zooma
 * (richiesta di Ale: il doppio tap zoom DEVE restare).
 */
@Composable
private fun ViewerPage(
    path: String,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    onZoom: (Float, Offset, Offset, IntSize) -> Unit,
    onOneFinger: (Offset, IntSize) -> Boolean,
    onDoubleTap: (Offset, IntSize) -> Unit
) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true) ||
        path.endsWith(".mkv", true) || path.endsWith(".3gp", true)
    // v1.1.60 (richiesta di Ale, stile YouTube): tieni premuto sul lato
    // DESTRO del video = avanti 2x, lato SINISTRO = riavvolgi 2x. Il
    // VideoView di Android non ha setPlaybackSpeed: il 2x si fa a salti
    // di seek (ogni 250ms si salta mezzo secondo di video)
    var videoRef by remember(path) { mutableStateOf<VideoView?>(null) }
    var holdSide by remember(path) { mutableStateOf(0) }
    LaunchedEffect(holdSide, path) {
        if (!isVideo || holdSide == 0) return@LaunchedEffect
        while (holdSide != 0) {
            val v = videoRef ?: break
            runCatching {
                if (holdSide == 2) {
                    val target = v.currentPosition + 500
                    v.seekTo(if (target >= v.duration) (v.duration - 1).coerceAtLeast(0) else target)
                } else {
                    v.seekTo((v.currentPosition - 500).coerceAtLeast(0))
                }
            }
            delay(250)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            // v1.1.60: pressione TENUTA sul lato destro/sinistro del video
            .pointerInput(path, isVideo) {
                if (!isVideo) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val sideRight = down.position.x > size.width / 2f
                    val slop = 8.dp.toPx()
                    var aborted = false
                    val held = withTimeoutOrNull(350L) {
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == down.id }
                            if (c == null || !c.pressed) {
                                aborted = true
                                break
                            }
                            if (c.positionChangeIgnoreConsumed().getDistance() > slop) {
                                aborted = true
                                break
                            }
                        }
                    } == null
                    if (!held || aborted) return@awaitEachGesture
                    holdSide = if (sideRight) 2 else 1
                    // si tiene finche' il dito resta premuto (se si muova
                    // troppo, subentra il pan e il 2x si ferma)
                    while (true) {
                        val e = withTimeoutOrNull(3000L) { awaitPointerEvent() } ?: break
                        val c = e.changes.firstOrNull { it.id == down.id }
                        if (c == null || !c.pressed) break
                        if (c.positionChangeIgnoreConsumed().getDistance() > slop) break
                    }
                    holdSide = 0
                }
            }
            .pointerInput(path) {
                // FIX v1.1.28 (richiesta di Ale: "se clicco 1 volta sulla
                // foto ovunque si chiude... non va bene"): il tap semplice
                // NON chiude piu' niente. Si chiude con il tasto Chiudi, il
                // tasto indietro o trascinando la foto verso il basso.
                detectTapGestures(
                    onDoubleTap = { onDoubleTap(it, size) }
                )
            }
            // FIX v1.1.27: gesto custom al posto di transformable (che rubava
            // i drag a un dito anche a zoom 1 e bloccava lo swipe del pager)
            .pointerInput(path) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    // FIX v1.1.30 (Ale: il doppio tap non toglieva lo zoom):
                    // il pan consumava ANCHE i micro-movimenti del secondo tap
                    // e detectTapGestures, che per scattare vuole l'up non
                    // consumato, non vedeva mai il doppio tap con la foto
                    // zoomata. Ora il consumo parte solo dopo il touch slop:
                    // il doppio tap resta pulito, il drag vero consuma come prima.
                    var moved = 0f
                    val slop = 8.dp.toPx()
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size > 1) {
                            // due dita: pizzico = zoom (+ pan del centroide)
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            if (zoomChange != 1f || panChange != Offset.Zero) {
                                onZoom(zoomChange, panChange, event.calculateCentroid(), size)
                                event.changes.forEach { it.consume() }
                            }
                        } else {
                            // una mano: se la foto e' zoomata la sposta e
                            // consuma (dopo lo slop); a zoom 1 NON consuma
                            // niente, cosi' il HorizontalPager scorre col dito
                            val change = pressed.first()
                            val delta = change.positionChange()
                            if (delta.x != 0f || delta.y != 0f) {
                                moved += kotlin.math.hypot(delta.x, delta.y)
                                if (onOneFinger(delta, size) && moved > slop) {
                                    change.consume()
                                }
                            }
                        }
                    }
                }
            },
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
        // v1.1.60: indicatore del 2x mentre si tiene premuto
        if (isVideo && holdSide != 0) {
            Text(
                if (holdSide == 2) "Avanti 2x" else "Indietro 2x",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 40.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xAA000000))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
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


/**
 * FIX v1.1.63 (richiesta di Ale): la foto o il video zoomato resta SEMPRE
 * incollato ai bordi del telefono: gli offset non possono mai superare i
 * margini dello schermo ingrandito (come le app ufficiali).
 */
private fun clampOffset(s: Float, ox: Float, oy: Float, page: IntSize): Offset {
    if (page.width <= 0 || page.height <= 0 || s <= 1f) return Offset.Zero
    val maxX = page.width * (s - 1f) / 2f
    val maxY = page.height * (s - 1f) / 2f
    return Offset(ox.coerceIn(-maxX, maxX), oy.coerceIn(-maxY, maxY))
}