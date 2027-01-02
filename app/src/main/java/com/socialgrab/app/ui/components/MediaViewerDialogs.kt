package com.socialgrab.app.ui.components

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalView
import com.socialgrab.app.upscale.UpscaleEngine
import com.socialgrab.app.upscale.UpscaleNative
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.graphics.Brush
import com.socialgrab.app.core.AppLogger
import kotlinx.coroutines.suspendCancellableCoroutine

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
    onDownload: ((String) -> Unit)? = null,
    // v1.2.6: chiamata quando il Rendi 4K produce la foto (la UI la aggiunge
    // al post SUBITO, senza chiudere e riaprire l'app)
    // v1.2.12 (richiesta di Ale): riceve ANCHE l'originale: la 4K va
    // SUBITO DOPO l'originale tra le foto del post, non in coda
    onUpscaled: ((originale: String, nuova: String) -> Unit)? = null
) {
    if (paths.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    // FIX v1.2.12 (bug di Ale: "arriva al 100% ma dov'è la foto?"): upBusy
    // va HOISTATO prima della Dialog: onDismissRequest (tap fuori) non
    // puo' chiudere il viewer mentre la catena 4K gira, altrimenti la
    // coroutine MUORE con la dialog, il JNI resta zombia col mutex in
    // mano e la foto non si salva MAI
    var upBusy by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = { if (!upBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        // v1.2.0 (richiesta di Ale): durante il Rendi 4K la foto resta
        // BLOCCATA a schermo: il tasto indietro non fa niente finche' non finisce
        var upResult by remember { mutableStateOf<String?>(null) }
        // v1.2.6 (richiesta di Ale): durante il confronto NON si chiude col
        // tasto indietro: SOLO "Fine confronto"
        BackHandler { if (!upBusy && upResult == null) onDismiss() }

        // FIX v1.1.26 (richiesta di Ale): solo col viewer aperto la rotazione
        // e' libera (FULL_SENSOR), cosi' le foto orizzontali e i video si
        // vedono a tutto schermo girando il telefono. Alla chiusura si torna
        // all'orientamento originale (portrait).
        val context = LocalContext.current
        // ===== v1.2.0 (richiesta di Ale): RENDI 4K =====
        var upStatus by remember { mutableStateOf("") }
        var upFraction by remember { mutableFloatStateOf(0f) }
        // v1.2.23: nome della config Vulkan in corso (es. "vulkan+fp32
        // tile 64 prepad 10"), mostrato sotto la percentuale del 4K
        var upCfgName by remember { mutableStateOf("") }
        var compareFraction by remember { mutableFloatStateOf(0.5f) }
        // v1.2.6 (richiesta di Ale): zoom DENTRO il confronto (pizzico e
        // doppio tap), per vedere da vicino cosa ha migliorato il 4K
        var cmpScale by remember { mutableFloatStateOf(1f) }
        var cmpOffX by remember { mutableFloatStateOf(0f) }
        var cmpOffY by remember { mutableFloatStateOf(0f) }
        var revealT by remember { mutableFloatStateOf(0f) }
        var waveTime by remember { mutableFloatStateOf(0f) }
        // FIX v1.2.12 (richiesta di Ale, URLATA: "prende tutto lo schermo"):
        // rapporto w/h della FOTO caricata: l'onda, la banda e la barra di
        // confronto vivono SOLO nel riquadro della foto, mai sullo schermo
        var photoRatio by remember { mutableFloatStateOf(0f) }
        // v1.2.10 (richiesta di Ale): se il deblur e' morto l'app SI FERMA e
        // chiede: continuare senza deblur o annullare. Mai avanti in silenzio.
        var deblurAskMsg by remember { mutableStateOf<String?>(null) }
        var deblurAskResume by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
        val chiediSenzaDeblur: suspend (String) -> Boolean = { motivo ->
            suspendCancellableCoroutine { cont ->
                deblurAskMsg = motivo
                deblurAskResume = { risposta ->
                    deblurAskMsg = null
                    deblurAskResume = null
                    if (cont.isActive) cont.resume(risposta) {}
                }
                cont.invokeOnCancellation {
                    deblurAskMsg = null
                    deblurAskResume = null
                }
            }
        }
        // v1.2.24 (richiesta di Ale): il CHOOSER dei modelli di nitidezza
        // SOSTITUISCE il vecchio dialog "Deblur pronto / Tutto compreso /
        // Solo 4K". Al click su Rendi 4K non parte NIENTE finche' Ale non
        // sceglie il modello: le onde si accendono SOLO dopo, quando la
        // catena gira davvero (prima partivano col dialog ancora aperto)
        var modelAsk by remember { mutableStateOf(false) }
        // v1.2.24 (richiesta di Ale, URLATA): lo STOP dopo il primo
        // passaggio. La bitmap VERA a piena risoluzione finisce nello
        // STESSO confronto di sempre (barra e zoom NON si toccano), con
        // sotto i bottoni della decisione. La bitmap resta dell'engine:
        // qui NON si ricicla MAI
        var midShow by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        var midIs4x by remember { mutableStateOf(false) }
        var midAskResume by remember { mutableStateOf<((UpscaleEngine.MidDecision) -> Unit)?>(null) }
        val mostraIntermedio: suspend (android.graphics.Bitmap, Boolean) -> UpscaleEngine.MidDecision = { bmp, is4x ->
            suspendCancellableCoroutine { cont ->
                midShow = bmp
                midIs4x = is4x
                midAskResume = { d ->
                    midShow = null
                    midAskResume = null
                    if (cont.isActive) cont.resume(d) {}
                }
                cont.invokeOnCancellation {
                    midShow = null
                    midAskResume = null
                }
            }
        }
        // FIX v1.2.2 (ANR delle 21:59): il check di compatibilita' carica la
        // libreria nativa (~30 MB) e interroga il driver Vulkan: farlo sul
        // thread dell'interfaccia a OGNI apertura del viewer congelava la UI.
        // Ora parte UNA volta su un thread in background e il risultato
        // resta cachato nel processo.
        var upCompat by remember { mutableStateOf<UpscaleEngine.CompatReport?>(null) }
        LaunchedEffect(Unit) {
            upCompat = withContext(Dispatchers.Default) { UpscaleEngine.compat(context) }
        }
        val upScope = rememberCoroutineScope()
        val upView = LocalView.current
        // v1.2.5: ONDE RIACCESE (Ale le aveva spente per la diagnosi ANR: il
        // colpevole era il bug dei tile nel C++, non l'effetto visivo).
        // shader AGSL dell'onda (API 33+); sui telefoni vecchi resta il
        // fallback a pulsazione di scala
        // v1.2.22: VIA la AGSL (ordine di Ale: torna l'onda BIANCA): niente
        // piu' RuntimeShader ne' RenderEffect: le 3 bande bianche sono
        // disegnate a mano nel drawWithContent dell'overlay: si vedono
        // SEMPRE, nessuna shader da compilare, nessun gate.
        // schermo sempre acceso mentre elabora
        DisposableEffect(upBusy) {
            if (upBusy) upView.keepScreenOn = true
            onDispose { upView.keepScreenOn = false }
        }
        // v1.2.13: flag ONE-SHOT (array normale, non uno State: si scrive
        // durante il draw senza far ri-comporre nulla) per loggare UNA
        // volta sola che l'onda si e' accesa davvero
        val waveLogged = remember { booleanArrayOf(false, false) }
        // percentuale letta dal motore nativo
        LaunchedEffect(upBusy) {
            while (upBusy) {
                upFraction = runCatching { UpscaleNative.progress() }.getOrDefault(0f)
                upCfgName = runCatching { UpscaleNative.upscaleConfigName() }.getOrDefault("")
                delay(200)
            }
        }
        // FIX v1.2.12 (richiesta di Ale: "va tutto a scatti"): il tempo
        // dell'onda ora è quello VERO del frame clock (prima +0.03 a ogni
        // frame: a 120 Hz del S23 girava il doppio e costava il doppio), e
        // l'onda si aggiorna MAX 30 volte al secondo: metà carico per la
        // GPU mentre il Vulkan del 4K se la mangia quasi tutta
        LaunchedEffect(upBusy, upResult) {
            var last = -1L
            var acc = 0f
            while (upBusy || (upResult != null && revealT < 0.999f)) {
                val t = withFrameNanos { it }
                if (last >= 0) {
                    acc += (t - last) / 1_000_000_000f
                    if (acc >= 1f / 30f) {
                        waveTime += acc
                        acc = 0f
                    }
                }
                last = t
            }
        }
        // a fine elaborazione: la foto NITIDA compare sopra l'originale con
        // un'onda che si spegne (reveal in fade), poi resta il confronto
        // v1.2.24: stesso reveal anche per lo STOP del primo passaggio
        LaunchedEffect(upResult, midShow) {
            if (upResult != null || midShow != null) {
                revealT = 0f
                animate(initialValue = 0f, targetValue = 1f, animationSpec = tween(1200)) { v, _ ->
                    revealT = v
                }
            }
        }
        // FIX v1.2.12 (bug di Ale: "arriva al 100% ma dov'è la foto?"): la
        // chiave è upBusy. Durante il 4K l'orientamento si BLOCCA sulla
        // posizione attuale: una rotazione (anche solo l'auto-rotate che
        // scatta da solo) RICREAVA l'activity, la dialog moriva con tutta
        // la sua memoria e la catena 4K moriva con lei. Finito il 4K si
        // torna a FULL_SENSOR come prima.
        DisposableEffect(upBusy) {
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
                    if (upBusy) {
                        // v1.2.12: durante il 4K niente rotazioni
                        if (context.resources.configuration.orientation ==
                            android.content.res.Configuration.ORIENTATION_LANDSCAPE
                        ) {
                            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        }
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    }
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
        // v1.2.6: "Fine confronto" sostituisce la pagina con la foto 4K:
        // serve una lista LOCALE (paths e' un parametro, non si tocca)
        var pagePaths by remember(paths) { mutableStateOf(paths) }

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
        // FIX v1.1.64 (richieste di Ale): dimensione VERA della foto/video
        // mostrata nella pagina (per i bordi incollati) e bordo alto della
        // barra Scarica/Chiudi (limite del pan verso il basso)
        var contentSize by remember { mutableStateOf(IntSize.Zero) }
        var barTotalPx by remember { mutableFloatStateOf(0f) }
        // padding 28dp della barra dal fondo dello schermo
        val barPadPx = with(LocalDensity.current) { 28.dp.toPx() }
        // v1.1.70 (richiesta di Ale, URLATA): la barra del player deve
        // rispondere SEMPRE al tap sul video e stare A FILO del bordo
        // inferiore dello schermo. controlsVisible vive QUI (genitore):
        // la pagina video la mostra/nasconde col tap, i bottoni
        // Scarica/Chiudi salgono sopra la barra quando c'e'.
        var controlsVisible by remember { mutableStateOf(true) }
        var controlsAliveTick by remember { mutableStateOf(0) }
        // v1.1.73 (richiesta di Ale): quando col tap spariscono le scritte,
        // sparisce ANCHE la barra di sistema (batteria, notifiche, ora):
        // immersive mode come Instagram/YouTube. Al ritorno dei controlli la
        // barra torna; dal bordo col dito si affaccia un momento.
        val viewerWindow = (androidx.compose.ui.platform.LocalView.current.parent as?
            androidx.compose.ui.window.DialogWindowProvider)?.window
        LaunchedEffect(controlsVisible) {
            val w = viewerWindow ?: return@LaunchedEffect
            runCatching {
                androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)?.let { controller ->
                    controller.systemBarsBehavior =
                        androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    if (controlsVisible) {
                        controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    } else {
                        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    }
                }
            }
        }
        DisposableEffect(viewerWindow) {
            onDispose {
                runCatching {
                    viewerWindow?.let { w ->
                        androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
                            ?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    }
                }
            }
        }
        val currentPath = pagePaths[pagerState.currentPage]
        val currentIsVideo = currentPath.endsWith(".mp4", true) || currentPath.endsWith(".webm", true) ||
            currentPath.endsWith(".mkv", true) || currentPath.endsWith(".3gp", true)
        // v1.2.20 (IL FIX DELL'ONDA E DELLA PATINA BIANCA, log 01/01 ore
        // 17:31: "onda ACCESA ... sulla foto 1439x2909" = TUTTO LO SCHERMO,
        // e la foto vera era 928x1152): photoRatio veniva settato SOLO
        // quando Coil finiva di disegnare. Ale cliccava 4K dopo un secondo
        // e mezzo, la foto non era ancora a schermo, photoRatio restava 0 e
        // il layer dell'onda si stendeva su TUTTO lo schermo VUOTO: il
        // RenderEffect AGSL deformava il vuoto e il driver lo dipingeva
        // come patina bianca. FIX DOPPIO:
        // 1) le dimensioni si leggono dal FILE (solo i bounds, veloce)
        //    APPENA cambia pagina: il layer dell'onda ha la forma della
        //    FOTO dal primo fotogramma, anche se Coil non ha ancora disegnato
        // 2) l'onda si accende SOLO quando l'overlay ha DAVVERO disegnato
        //    (overlayDrawn): mai un RenderEffect su un layer vuoto
        LaunchedEffect(currentPath) {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(currentPath, o)
                    if (o.outWidth > 0 && o.outHeight > 0) o.outWidth.toFloat() / o.outHeight.toFloat() else 0f
                }.getOrDefault(0f)
            }
            if (r > 0f) photoRatio = r
        }
        // v1.2.21 (log 01/01: "onda AGSL ACCESA" nei log ma PARTITA MAI):
        // il gate overlayDrawn aspettava lo stato Success di Coil, che
        // nell'overlay NON arrivava mai -> renderEffect restava null per
        // sempre. ADDIO Coil nell'overlay: le bitmap le decodifichiamo NOI
        // (max 1080px di lato) e le disegniamo NOI dentro il layer: il gate
        // diventa "c'e' la bitmap?", vero appena la decode finisce (~1s).
        var waveBmp by remember(currentPath) { mutableStateOf<android.graphics.Bitmap?>(null) }
        var resultBmp by remember(upResult) { mutableStateOf<android.graphics.Bitmap?>(null) }
        // v1.2.24 (richiesta di Ale: "il risultato che vedo deve essere
        // quello REALE non una roba grezza"): nel confronto del primo
        // passaggio anche l'ORIGINALE va decodificato a PIENA risoluzione
        var origFullBmp by remember(currentPath) { mutableStateOf<android.graphics.Bitmap?>(null) }
        LaunchedEffect(currentPath) {
            waveBmp = withContext(Dispatchers.IO) { decodeSampled(currentPath, 1080) }
            AppLogger.log(
                "VIEWER",
                "overlay: foto decodata " + (waveBmp?.width ?: 0) + "x" + (waveBmp?.height ?: 0)
            )
        }
        LaunchedEffect(upResult) {
            val p = upResult
            // v1.2.24: anche il risultato del 4K finito si decodifica a
            // PIENA risoluzione (prima maxSide 1080: allo zoom la foto
            // sembrava GREZZA coi gradini mentre il file salvato era morbido)
            resultBmp = if (p != null) withContext(Dispatchers.IO) { decodeSampled(p, 16384) } else null
        }
        LaunchedEffect(midShow) {
            if (midShow != null && origFullBmp == null) {
                origFullBmp = withContext(Dispatchers.IO) { decodeSampled(currentPath, 16384) }
                AppLogger.log(
                    "VIEWER",
                    "confronto reale: originale a piena risoluzione " + (origFullBmp?.width ?: 0) + "x" + (origFullBmp?.height ?: 0)
                )
            }
        }
        // v1.2.0: il pulsante Rendi 4K c'e' solo sulle FOTO e solo se il
        // telefono passa il controllo (arm64 + RAM + Vulkan)
        // v1.2.12 (richiesta di Ale): su una foto gia' 4K il bottone
        // RICOMPARE: il motore la riconosce dal "_4k" nel nome e fa il
        // RIPASSO (deblur + microcontrast alla stessa grandezza, salva
        // come nome_d.png). Prima il bottone spariva e non si poteva
        // rifare il 4K su una foto gia' processata.
        val is4kCandidate = !currentIsVideo && upCompat?.compatible == true
        // v1.2.24: il click su Rendi 4K apre SOLO il chooser: niente
        // elaborazione e niente onde prima della scelta di Ale
        val avvia4k: (UpscaleEngine.SharpModel) -> Unit = { m ->
            if (!upBusy && !currentIsVideo) {
                upBusy = true
                upStatus = "Preparo..."
                upFraction = 0f
                upResult = null
                midShow = null
                compareFraction = 0.5f
                cmpScale = 1f
                cmpOffX = 0f
                cmpOffY = 0f
                upScope.launch {
                    try {
                        val res = UpscaleEngine.rendi4k(context, currentPath, m, { s -> upStatus = s }, chiediSenzaDeblur, mostraIntermedio)
                        if (res != null) {
                            upResult = res.absolutePath
                            onUpscaled?.invoke(currentPath, res.absolutePath)
                        } else {
                            Toast.makeText(
                                context,
                                upStatus.ifBlank { "Rendi 4K non riuscito" },
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } finally {
                        // v1.2.10: anche se il 4K viene annullato o
                        // cancellato col dialog aperto, il viewer non
                        // resta mai bloccato
                        upBusy = false
                    }
                }
            }
        }
        val onRendi4k: () -> Unit = { if (!upBusy && !currentIsVideo) modelAsk = true }
        // nuova pagina = barra visibile di nuovo
        LaunchedEffect(pagerState.currentPage) { controlsVisible = true }
        // timer: la barra si nasconde da sola dopo 3 secondi, MA ogni
        // tocco della seekbar o del play/pausa rinnova il timer (niente
        // barra che sparisce mentre la trascini col dito)
        LaunchedEffect(controlsVisible, controlsAliveTick, pagerState.currentPage) {
            if (!currentIsVideo) return@LaunchedEffect
            if (controlsVisible) {
                delay(3000)
                controlsVisible = false
            }
        }
        LaunchedEffect(pagerState.currentPage) {
            scale = 1f
            offsetX = 0f
            offsetY = 0f
            cmpScale = 1f
            cmpOffX = 0f
            cmpOffY = 0f
            contentSize = IntSize.Zero
            // v1.2.0: cambio pagina = niente piu' risultato/confronto 4K
            if (!upBusy) {
                upResult = null
                revealT = 0f
            }
        }

        // Lambda di gesto: catturano gli stati STABILI sopra, quindi vedono
        // sempre il valore attuale anche se il blocco pointerInput e' partito
        // molte ricomposizioni prima.
        // FIX v1.1.63 (richieste di Ale): lo zoom va SUL PUNTO dove
        // stanno le dita (pizzico) o dove si fa il doppio tap, NON sul
        // centro; la foto/video resta sempre incollata ai bordi del
        // telefono (clampOffset); pizzico max 10x (v1.1.64); doppio tap 2x.
        val onZoom: (Float, Offset, Offset, IntSize) -> Unit = { zoomChange, pan, centroid, page ->
            val oldScale = scale
            val newScale = (scale * zoomChange).coerceIn(1f, 10f)
            if (newScale > 1f) {
                // il punto tra le dita resta sotto le dita
                val d = centroid - Offset(page.width / 2f, page.height / 2f)
                val ratio = newScale / oldScale
                val nx = d.x - (d.x - offsetX) * ratio + pan.x
                val ny = d.y - (d.y - offsetY) * ratio + pan.y
                val cl = clampOffset(newScale, nx, ny, page, contentSize, barTotalPx)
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
                val cl = clampOffset(scale, offsetX + delta.x, offsetY + delta.y, page, contentSize, barTotalPx)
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
                val cl = clampOffset(newScale, d.x - d.x * newScale, d.y - d.y * newScale, page, contentSize, barTotalPx)
                scale = newScale
                offsetX = cl.x
                offsetY = cl.y
            }
        }

        // Trascinamento verso il basso per chiudere (swipe-down dismiss)
        var dismissDrag by remember { mutableFloatStateOf(0f) }
        var dismissAlpha by remember { mutableFloatStateOf(1f) }
        // v1.2.19 (richiesta di Ale): mentre il 2x del video e' TENUTO
        // PREMUTO, il gesto swipe-down/up per chiudere non deve partire:
        // il dito che si muove sopra/sotto mentre si tiene il 2x non deve
        // trascinarsi dietro la foto per chiuderla
        var videoHold2x by remember { mutableStateOf(false) }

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
                        // v1.2.0: niente swipe-down per chiudere durante il 4K
                        // FIX v1.2.4 (ANR delle 23:59, beccato dal watchdog con
                        // lo stack): uscire dal blocco SENZA aver atteso nessun
                        // evento fa girare il loop interno di awaitEachGesture
                        // a vuoto: spin al 100% sul thread dell'interfaccia =
                        // app congelata per sempre (e il 4K lanciato sullo
                        // stesso thread non partiva mai: per questo nel log non
                        // c'erano righe 4K). Ora aspetto il tocco e lo ignoro.
                        if (upBusy) {
                            awaitFirstDown(requireUnconsumed = false)
                            return@awaitEachGesture
                        }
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
                            if (!isVertical && scale <= 1f && upResult == null && !upBusy && !videoHold2x &&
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
                // v1.2.25 (bug di Ale: zoom e bottoni MORTI nello STOP del
                // primo passaggio): il pager si blocca da QUI, cosi' il box
                // che mangiava i gesti non serve piu' durante lo STOP
                userScrollEnabled = !upBusy && midShow == null,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                ViewerPage(
                    path = pagePaths[page],
                    scale = scale,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    onZoom = onZoom,
                    onOneFinger = onOneFinger,
                    onDoubleTap = onDoubleTap,
                    onContentSize = { contentSize = it },
                    barTotalPx = barTotalPx,
                    controlsVisible = controlsVisible,
                    onToggleControls = { controlsVisible = !controlsVisible },
                    onControlsAlive = { controlsAliveTick++ },
                    onHold2x = { videoHold2x = it },
                    isCurrent = page == pagerState.currentPage
                )
            }

            // contatore file del post (es. "2/5") - v1.1.73: in fade col tap
            // v1.1.74 (bug di Ale: "la barra e' al centro dello schermo"):
            // l'align dentro il contenuto di AnimatedVisibility NON vale (il
            // figlio non e' piu' un figlio diretto del Box): l'align va sul
            // MODIFIER di AnimatedVisibility, che del Box e' figlio diretto
            AnimatedVisibility(
                visible = controlsVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                if (pagePaths.size > 1) {
                    Text(
                        "${pagerState.currentPage + 1}/${pagePaths.size}",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(top = 40.dp)
                    )
                }
            }

            // v1.2.23 (richiesta di Ale: "non ricordo piu' quale
            // versione della foto ho gia' fatto col 4K"): il NOME DEL FILE
            // in basso a sinistra, SEMPRE visibile (non in fade col tap):
            // se e' il risultato 4K mostra il nome del file 4K, altrimenti
            // quello della foto originale
            Text(
                (upResult ?: currentPath).substringAfterLast('/'),
                color = Color.White.copy(alpha = 0.75f),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .background(Color(0x66000000), RoundedCornerShape(8.dp))
                    .padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 8.dp)
            )

            // FIX v1.1.64 (richiesta di Ale): misuro lo spazio che occupa
            // dal fondo la barra Scarica/Chiudi (altezza + padding): la
            // foto non scende mai sotto quella riga
            // v1.1.73: anche la barra Scarica/Chiudi va in fade col tap
            // v1.2.24 (richiesta di Ale): durante il confronto i 3 bottoni
            // sotto SPARISCONO (Scarica, Rendi 4K, Chiudi): resta SOLO il
            // confronto col suo Fine confronto (o i bottoni della decisione
            // del primo passaggio)
            AnimatedVisibility(
                visible = controlsVisible && upResult == null && midShow == null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                ViewerButtons(
                    Modifier
                        .onGloballyPositioned { barTotalPx = it.size.height + barPadPx },
                    // v1.2.12: durante il 4K il bottone Chiudi non chiude
                    // (la catena deve arrivare viva alla fine)
                    { if (!upBusy) onDismiss() },
                    onDownload?.let { cb -> { cb(pagePaths[pagerState.currentPage]) } },
                    bottomExtra = if (currentIsVideo && controlsVisible) 30.dp else 0.dp,
                    onRendi4k = if (is4kCandidate) onRendi4k else null,
                    busy4k = upBusy
                )
            }

            // ===== v1.2.0 (richiesta di Ale): overlay RENDI 4K =====
            // Durante l'elaborazione: la foto resta a schermo con l'onda che
            // pulsa (stile ChatGPT) e lo stato al centro. A fine: la foto
            // nitida compare SOPRA l'originale con l'onda che si spegne in
            // fade, poi resta la linea verticale di confronto prima/dopo.
            // v1.2.24: il confronto attivo: quello finale del 4K salvato
            // (come sempre) OPPURE lo STOP del primo passaggio (stessa
            // barra, stesso zoom: NON si toccano)
            val cmpActive = (midShow != null) || (!upBusy && upResult != null)
            if (upBusy || upResult != null || midShow != null) {
                // v1.2.0: mentre elabora questo box mangia TUTTI i gesti
                // (swipe del pager, pizzico, tap): la pagina resta bloccata
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(upBusy, midShow != null) {
                            // v1.2.26 (bug di Ale: "i bottoni continua /
                            // salva qui / annulla non funzionano nessuno"):
                            // durante lo STOP upBusy resta TRUE perche' la
                            // coroutine dell'engine e' sospesa dentro rendi4k
                            // (il finally non e' ancora girato), quindi il
                            // gate v1.2.25 non spegneva MAI questo box durante
                            // lo STOP e i click dei bottoni morivano mangiati
                            // (il tap del clickable vuole l'up NON consumato;
                            // lo zoom invece ignora i consumi, per questo
                            // zoomava mentre i bottoni no). Ora il box mangia
                            // SOLO durante l'elaborazione VERA (upBusy E
                            // niente STOP in corso): durante lo STOP si
                            // spegne e i gesti puliti arrivano a bottoni,
                            // barra e doppio tap, identico al confronto
                            // finale v1.2.23. Il pager resta bloccato da
                            // userScrollEnabled.
                            if (!upBusy || midShow != null) return@pointerInput
                            awaitEachGesture {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    e.changes.forEach { it.consume() }
                                    if (e.changes.all { !it.pressed }) break
                                }
                            }
                        }
                ) {
                    // nel confronto l'ORIGINALE sta sotto: si vede a destra
                    // della linea verticale
                    if (cmpActive) {
                        // v1.2.21: niente piu' Coil nemmeno qui: la bitmap
                        // originale la abbiamo NOI (waveBmp), si disegna con
                        // drawFit (stessa matematica Fit di prima)
                        Box(
                            Modifier
                                // v1.2.12 (Ale: "prende tutto lo schermo e
                                // non va bene"): l'overlay vive nel RIQUADRO
                                // DELLA FOTO, non su tutto lo schermo
                                .then(
                                    if (photoRatio > 0f) Modifier.aspectRatio(photoRatio)
                                    else Modifier.fillMaxSize()
                                )
                                .align(Alignment.Center)
                                .graphicsLayer {
                                    scaleX = cmpScale
                                    scaleY = cmpScale
                                    translationX = cmpOffX
                                    translationY = cmpOffY
                                }
                                .drawWithContent {
                                    drawContent()
                                    // v1.2.24: nello STOP del primo
                                    // passaggio l'originale va a PIENA
                                    // risoluzione (non la waveBmp a 1080)
                                    drawFit(if (midShow != null) origFullBmp else waveBmp)
                                }
                        )
                    }
                    // SOPRA: durante l'elaborazione l'originale con l'onda,
                    // dopo la foto NITIDA (clippata dalla linea di confronto).
                    // v1.2.21: il contenuto del layer e' la NOSTRA bitmap
                    // (disegnata da noi col drawFit PIU' DENTRO della
                    // graphicsLayer): il renderEffect dell'onda la deforma
                    // DAVVERO, e il gate e' "c'e' la bitmap?", non piu' lo
                    // stato di Coil.
                    // v1.2.24: nello STOP si mostra la bitmap VERA del
                    // primo passaggio (piena risoluzione), non una preview
                    val showBmp = when {
                        midShow != null -> midShow
                        upResult != null -> resultBmp
                        else -> waveBmp
                    }
                    Box(
                        Modifier
                            .then(
                                if (photoRatio > 0f) Modifier.aspectRatio(photoRatio)
                                else Modifier.fillMaxSize()
                            )
                            .align(Alignment.Center)
                            .drawWithContent {
                                val scope = this
                                if (cmpActive && revealT >= 0.999f) {
                                    // v1.2.22 (bug di Ale: "spostandola a destra
                                    // e sinistra non confronta un cazzo, e'
                                    // tutto sballato"): questo drawWithContent
                                    // sta FUORI dal graphicsLayer nella catena
                                    // dei modifier, quindi il clipRect agisce
                                    // in SPAZIO SCHERMO, lo stesso della
                                    // linea.
                                    // v1.2.26 (bug di Ale: "il riquadro della
                                    // foto nitida non zoomma, sopra e sotto
                                    // vedo solo la sfocata"): il clip stava a
                                    // bordi FISSI del riquadro (left=0, top=0,
                                    // bottom=h), quindi zoommando lo sharp
                                    // oltre il riquadro veniva nascosto
                                    // mentre l'originale (Box senza clip)
                                    // zoomava libero oltre i bordi. Ora il
                                    // clip segue i bordi della foto ZOOMMATA,
                                    // stessa formula della linea: sharp e
                                    // originale occupano lo STESSO rettangolo
                                    // zoomato tagliati dalla linea, tutt'uno a
                                    // qualsiasi zoom, in ogni confronto (STOP
                                    // e finale). A zoom 1 xLeft=0, yTop=0,
                                    // yBottom=h: identico a prima.
                                    val xLeft = size.width / 2f - size.width / 2f * cmpScale + cmpOffX
                                    val yTop = size.height / 2f - size.height / 2f * cmpScale + cmpOffY
                                    val yBottom = size.height / 2f + size.height / 2f * cmpScale + cmpOffY
                                    clipRect(xLeft, yTop, size.width * compareFraction, yBottom) { scope.drawContent() }
                                } else {
                                    drawContent()
                                }
                            }
                            .graphicsLayer {
                                // v1.2.22 (ordine di Ale: "sto fatto di
                                // deformare la foto non lo sai fare... torna
                                // alla roba onda bianca che si muove in
                                // orizzontale, mettine 3 molto marcate"):
                                // VIA tutta la deformazione AGSL (shader,
                                // renderEffect, re-record forzato: il
                                // macchinario che non si vedeva comunque):
                                // l'onda ora sono 3 BANDE BIANCHE disegnate
                                // a mano nel drawWithContent qui sotto: si
                                // vedono SEMPRE, su qualsiasi API.
                                scaleX = cmpScale
                                scaleY = cmpScale
                                translationX = cmpOffX
                                translationY = cmpOffY
                                alpha = if (upBusy && midShow == null) 1f else revealT
                            }
                            .drawWithContent {
                                drawContent()
                                drawFit(showBmp)
                                // v1.2.23 (richiesta di Ale): le bande
                                // tornano DIAGONALI (25 gradi, come
                                // all'inizio), piu' LARGHE (un quarto della
                                // larghezza dello schermo) e con i bordi
                                // SFOCATI (gradiente a 5 fermate), sfalsate
                                // di 1/3, visibili dall'inizio del 4K fino
                                // a quando parte il confronto (fade col reveal)
                                // v1.2.24 (fix ONDE, ordine di Ale): le bande
                                // vivono SOLO dentro il riquadro della FOTO
                                // (clipRect sul riquadro, FUORI dal rotate:
                                // nemmeno un millimetro fuori), sono PIU'
                                // LARGHE (40% della foto) e il giro e' corto
                                // (span = w + bw): le 3 bande sfalsate di 1/3
                                // si rincorrono in movimento CONTINUO, sempre
                                // 2-3 visibili insieme, mai una sola
                                // bacchetta sperduta. E girano SOLO quando
                                // la catena elabora DAVVERO: mai durante lo
                                // STOP del primo passaggio
                                if ((upBusy && midShow == null) || (upResult != null && revealT < 0.999f)) {
                                    val bandAlpha = if (upBusy) 0.45f else 0.45f * (1f - revealT)
                                    val w = size.width
                                    val hh = size.height
                                    val bw = w * 0.40f
                                    val span = w + bw
                                    clipRect(0f, 0f, w, hh) {
                                        for (i in 0 until 3) {
                                            val phase = (((waveTime * 0.35f + i / 3f) % 1f) + 1f) % 1f
                                            val bx = phase * span - bw
                                            rotate(25f, pivot = Offset(w / 2f, hh / 2f)) {
                                                drawRect(
                                                    brush = Brush.horizontalGradient(
                                                        colors = listOf(
                                                            Color.White.copy(alpha = 0f),
                                                            Color.White.copy(alpha = bandAlpha * 0.5f),
                                                            Color.White.copy(alpha = bandAlpha),
                                                            Color.White.copy(alpha = bandAlpha * 0.5f),
                                                            Color.White.copy(alpha = 0f)
                                                        ),
                                                        startX = bx,
                                                        endX = bx + bw
                                                    ),
                                                    topLeft = Offset(bx, -hh),
                                                    size = Size(bw, hh * 3f)
                                                )
                                            }
                                        }
                                    }
                                    if (!waveLogged[0]) {
                                        waveLogged[0] = true
                                        AppLogger.log(
                                            "VIEWER",
                                            "onda: 3 bande DIAGONALI larghe SOLO dentro la foto (" +
                                                w.toInt() + "x" + size.height.toInt() + ")"
                                        )
                                    }
                                }
                            }
                    )
                    // v1.2.14 (ordine di Ale, 01/01/2027: "NON una cosa
                    // bianca che passa in diagonale sopra la foto"): lo
                    // shimmer a banda bianca e' CANCELLATO per sempre.
                    // Resta SOLO la deformazione AGSL della foto (e la
                    // pulsazione di scala come fallback su API < 33): la
                    // foto si muove da sola, niente piu' veli bianchi sopra.
                    // stato durante l'elaborazione (NON durante lo STOP:
                    // lì comanda il confronto del primo passaggio)
                    if (upBusy && midShow == null) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xAA000000))
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                upStatus.ifBlank { "Elaboro in 4K..." },
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            if (upFraction > 0f) {
                                Text(
                                    // v1.2.23 (bug del 400%): clamp a 100,
                                    // il totale ora e' quello della config
                                    // in corso (lo scrive il figlio)
                                    "${(upFraction * 100).toInt().coerceAtMost(100)}%",
                                    color = Color.White.copy(alpha = 0.8f),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            // v1.2.23 (richiesta di Ale: "VOGLIO SAPERE
                            // QUALE CONFIGURAZIONE STA GIRANDO"): nome
                            // della config Vulkan in corso, sotto la
                            // percentuale
                            if (upCfgName.isNotBlank()) {
                                Text(
                                    upCfgName,
                                    color = Color.White.copy(alpha = 0.6f),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                    // confronto prima/dopo: linea verticale trascinabile
                    // v1.2.24: lo STESSO confronto (barra e zoom NON si
                    // toccano) vale anche per lo STOP del primo passaggio
                    if (cmpActive && revealT >= 0.999f) {
                        // v1.2.12 (Ale: "prende tutto lo schermo e non va
                        // bene"): la barra di confronto vive nel RIQUADRO
                        // DELLA FOTO: linea, drag e tap restano dentro la
                        // foto, cosi' la frazione vale nello spazio foto
                        // (lo stesso del clip: niente piu' tagli spostati)
                        Box(
                            Modifier
                                .then(
                                    if (photoRatio > 0f) Modifier.aspectRatio(photoRatio)
                                    else Modifier.fillMaxSize()
                                )
                                .align(Alignment.Center)
                                .pointerInput(Unit) {
                                    // v1.2.23 (richiesta di Ale, URLATA:
                                    // "un dito muove la FOTO, la barra si
                                    // muove SOLO se la TOCCO"): HIT-TEST sul
                                    // dito che scende. SULLA barra (48 dp
                                    // attorno alla linea) = muove SOLO la
                                    // barra. ALTROVE con zoom attivo = pan
                                    // della foto zoommata. Senza zoom e fuori
                                    // dalla barra il gesto NON si consuma:
                                    // sale al viewer e la foto si sposta
                                    // come sempre. DUE dita = pizzico che
                                    // zooma e sposta.
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val barX = size.width * compareFraction
                                        val onBar = abs(down.position.x - barX) <= 48.dp.toPx()
                                        var wasMulti = false
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val pressed = event.changes.filter { it.pressed }
                                            if (pressed.isEmpty()) break
                                            if (pressed.size > 1) {
                                                wasMulti = true
                                                val zoomChange = event.calculateZoom()
                                                val panChange = event.calculatePan()
                                                if (zoomChange != 1f || panChange != Offset.Zero) {
                                                    cmpScale = (cmpScale * zoomChange).coerceIn(1f, 8f)
                                                    if (cmpScale <= 1.001f) {
                                                        cmpScale = 1f
                                                        cmpOffX = 0f
                                                        cmpOffY = 0f
                                                    } else {
                                                        val maxX = size.width * (cmpScale - 1f) / 2f
                                                        val maxY = size.height * (cmpScale - 1f) / 2f
                                                        cmpOffX = (cmpOffX + panChange.x).coerceIn(-maxX, maxX)
                                                        cmpOffY = (cmpOffY + panChange.y).coerceIn(-maxY, maxY)
                                                    }
                                                    event.changes.forEach { it.consume() }
                                                }
                                            } else if (onBar) {
                                                val change = pressed.first()
                                                val delta = change.positionChange()
                                                if (delta.x != 0f) {
                                                    compareFraction = (compareFraction + delta.x / size.width)
                                                        .coerceIn(0.03f, 0.97f)
                                                    change.consume()
                                                }
                                            } else if (!wasMulti && cmpScale > 1.001f) {
                                                val change = pressed.first()
                                                val delta = change.positionChange()
                                                if (delta != Offset.Zero) {
                                                    val maxX = size.width * (cmpScale - 1f) / 2f
                                                    val maxY = size.height * (cmpScale - 1f) / 2f
                                                    cmpOffX = (cmpOffX + delta.x).coerceIn(-maxX, maxX)
                                                    cmpOffY = (cmpOffY + delta.y).coerceIn(-maxY, maxY)
                                                    change.consume()
                                                }
                                            }
                                            // dito fuori dalla barra senza zoom:
                                            // NON consumo niente, il gesto passa
                                            // al viewer (pan della foto pagina)
                                        }
                                    }
                                }
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                        // v1.2.23: il tap sposta la barra
                                        // SOLO se cade VICINO alla linea
                                        // (48 dp): un tap altrove va al viewer
                                        onTap = { offset ->
                                            if (cmpScale <= 1f &&
                                                abs(offset.x - size.width * compareFraction) <= 48.dp.toPx()
                                            ) {
                                                compareFraction = (offset.x / size.width.toFloat())
                                                    .coerceIn(0.03f, 0.97f)
                                            }
                                        },
                                        onDoubleTap = { _ ->
                                            if (cmpScale > 1f) {
                                                cmpScale = 1f
                                                cmpOffX = 0f
                                                cmpOffY = 0f
                                            } else {
                                                cmpScale = 2.5f
                                                cmpOffX = 0f
                                                cmpOffY = 0f
                                            }
                                        }
                                    )
                                }
                        ) {
                            Canvas(Modifier.fillMaxSize()) {
                                // v1.2.22 (ordine di Ale: "quando zoommo la
                                // barra RESTA PICCOLA come la foto non
                                // zoomata: deve ALLARGARSI e RIMPICCIOLIRSI in
                                // base a dove stanno le due foto azzeccate
                                // una sopra l'altra"): la linea e' LUNGA
                                // QUANTO LA FOTO ZOOMMATA: il layer scala il
                                // contenuto attorno al centro e lo trasla di
                                // cmpOffY, quindi i bordi verticali della
                                // foto zoommata stanno a y1/y2 (spazio
                                // schermo). Senza zoom coincidono col
                                // riquadro, con lo zoom la linea copre TUTTA
                                // la foto visibile.
                                val x = size.width * compareFraction
                                val y1 = size.height / 2f - size.height / 2f * cmpScale + cmpOffY
                                val y2 = size.height / 2f + size.height / 2f * cmpScale + cmpOffY
                                drawLine(
                                    Color.White,
                                    Offset(x, y1),
                                    Offset(x, y2),
                                    strokeWidth = 3.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                                drawCircle(
                                    Color.White,
                                    radius = 22.dp.toPx() / 2f,
                                    center = Offset(x, ((y1 + y2) / 2f).coerceIn(0f, size.height))
                                )
                            }
                        }
                        // v1.2.22 (bug di Ale: "il pulsante Fine confronto
                        // non funziona piu', devo chiudere l'app"): il
                        // bottone era DENTRO il Box del confronto, e il
                        // gesto della barra consuma OGNI movimento del dito
                        // (anche mezzo pixel): il click del bottone muore al
                        // primo cambio consumato. Ora e' FUORI dal Box dei
                        // gesti: il click arriva SEMPRE, il confronto si
                        // chiude sempre.
                        if (midShow == null) {
                            TextButton(
                                onClick = {
                                    upResult = null
                                    cmpScale = 1f
                                    cmpOffX = 0f
                                    cmpOffY = 0f
                                },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 40.dp, end = 12.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0x88000000))
                            ) { Text("Fine confronto", color = Color.White) }
                        } else {
                            // v1.2.24 (richiesta di Ale): davanti al
                            // risultato VERO del primo passaggio la decisione
                            // e' SOLO sua. Stesso posto dello "Fine confronto"
                            // (fuori dai gesti della barra: il click arriva
                            // sempre). Per i modelli 4x niente "Continua":
                            // il 4x l'hanno gia' fatto loro
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 28.dp)
                            ) {
                                if (!midIs4x) {
                                    TextButton(
                                        onClick = { midAskResume?.invoke(UpscaleEngine.MidDecision.CONTINUA) },
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Color(0x88000000))
                                    ) { Text("Continua col 4x", color = Color.White) }
                                    Spacer(Modifier.width(8.dp))
                                }
                                TextButton(
                                    onClick = { midAskResume?.invoke(UpscaleEngine.MidDecision.SALVA) },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0x88000000))
                                ) { Text("Salva qui", color = Color.White) }
                                Spacer(Modifier.width(8.dp))
                                TextButton(
                                    onClick = { midAskResume?.invoke(UpscaleEngine.MidDecision.ANNULLA) },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0x88000000))
                                ) { Text("Annulla", color = Color.White) }
                            }
                        }
                    }
                }
            }
            // v1.2.10: il dialog della decisione di Ale: "il deblur e'
            // morto, continuo senza?" (mai piu' avanti in silenzio)
            if (deblurAskMsg != null && deblurAskResume != null) {
                AlertDialog(
                    onDismissRequest = { deblurAskResume?.invoke(false) },
                    title = { Text("Deblur non disponibile") },
                    text = { Text(deblurAskMsg ?: "") },
                    confirmButton = {
                        TextButton(onClick = { deblurAskResume?.invoke(true) }) { Text("Sì, continua senza deblur") }
                    },
                    dismissButton = {
                        TextButton(onClick = { deblurAskResume?.invoke(false) }) { Text("No, annulla il 4K") }
                    }
                )
            }
            // v1.2.24 (richiesta di Ale): il CHOOSER dei modelli di
            // nitidezza al Rendi 4K. Sostituisce il vecchio dialog "Deblur
            // pronto / Tutto compreso / Solo 4K": la scelta del modello E'
            // la scelta sulla catena. I 4x fanno tutto loro (dopo lo stop
            // si decide solo salva o annulla), gli 1x passano dallo stop e
            // poi UltraSharp se Ale dice continua
            if (modelAsk) {
                AlertDialog(
                    onDismissRequest = { modelAsk = false },
                    title = { Text("Quale nitidezza?") },
                    text = {
                        Column {
                            UpscaleEngine.SharpModel.values().forEach { m ->
                                TextButton(
                                    onClick = {
                                        modelAsk = false
                                        avvia4k(m)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        horizontalAlignment = Alignment.Start
                                    ) {
                                        Text(m.label)
                                        Text(
                                            m.sub,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color.White.copy(alpha = 0.6f)
                                        )
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        TextButton(onClick = { modelAsk = false }) { Text("Annulla") }
                    }
                )
            }
        }
    }
}

/**
 * Una pagina del viewer: foto zoomabile o video. v1.1.73: il tap mostra e
 * nasconde TUTTE le scritte (foto e video, zoomati o no, barra di sistema
 * compresa), il doppio tap zooma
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
    onDoubleTap: (Offset, IntSize) -> Unit,
    onContentSize: (IntSize) -> Unit
,
    barTotalPx: Float,
    controlsVisible: Boolean,
    onToggleControls: () -> Unit,
    onControlsAlive: () -> Unit,
    onHold2x: (Boolean) -> Unit = {},
    // v1.2.22 (bug di Ale: "il video e' in posizione 4/7, l'audio si sente
    // gia' in 3/7"): true SOLO se questa pagina e' quella sullo schermo: il
    // player non parte (e non si sente) quando il pager compone la pagina
    // vicina per lo swipe
    isCurrent: Boolean = true
) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true) ||
        path.endsWith(".mkv", true) || path.endsWith(".3gp", true)
    // FIX v1.1.64 (richiesta di Ale): dimensione della pagina e della foto
    // VERA mostrata (solo bounds del file, decodifica leggera), per tenere
    // incollati i bordi della foto e non quelli della cornice
    var pageSize by remember(path) { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(path, pageSize) {
        if (isVideo || pageSize.width <= 0 || pageSize.height <= 0) {
            return@LaunchedEffect
        }
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                val opts = android.graphics.BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                android.graphics.BitmapFactory.decodeFile(path, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    IntSize(opts.outWidth, opts.outHeight)
                } else {
                    null
                }
            }.getOrNull()
        } ?: return@LaunchedEffect
        val ar = bmp.width.toFloat() / bmp.height.toFloat()
        var dw = pageSize.width.toFloat()
        var dh = dw / ar
        if (dh > pageSize.height.toFloat()) {
            dh = pageSize.height.toFloat()
            dw = dh * ar
        }
        onContentSize(IntSize(dw.toInt().coerceAtLeast(1), dh.toInt().coerceAtLeast(1)))
    }
    // v1.1.60 (richiesta di Ale, stile YouTube): tieni premuto sul lato
    // DESTRO del video = avanti 2x, lato SINISTRO = riavvolgi 2x. Il
    // VideoView di Android non ha setPlaybackSpeed: il 2x si fa a salti
    // di seek (ogni 250ms si salta mezzo secondo di video)
    // FIX v1.1.64 (richieste di Ale): il 2x tenuto premuto e' la VELOCITA' VERA
    // del player (niente piu' salti di seek che bloccavano il video o lo
    // rimandavano al capo): avanti 2x fluido finche' il dito resta premuto
    // (e se il video finisce ricomincia da capo SEMPRE a 2x), indietro 2x che
    // si FERMA a 0 secondi, al rilascio si torna a 1x.
    var playerRef by remember(path) { mutableStateOf<MediaPlayer?>(null) }
    // v1.2.22: copia "viva" di isCurrent leggibile DALLA factory dell'AndroidView
    // (la factory gira una volta sola: il parametro diretto diventerebbe stale)
    val isCurrentNow = remember(path) { mutableStateOf(isCurrent) }
    LaunchedEffect(isCurrent) { isCurrentNow.value = isCurrent }
    var holdSide by remember(path) { mutableStateOf(0) }
    LaunchedEffect(holdSide, path) {
        if (!isVideo) return@LaunchedEffect
        val mp = playerRef ?: return@LaunchedEffect
        if (holdSide == 2) {
            setPlayerSpeed(mp, 2f)
            while (holdSide == 2) {
                if (runCatching { mp.isPlaying }.getOrDefault(false) &&
                    playerSpeed(mp) != 2f
                ) {
                    setPlayerSpeed(mp, 2f)
                }
                delay(200)
            }
        } else if (holdSide == 1) {
            while (holdSide == 1) {
                val mp2 = playerRef ?: break
                runCatching { mp2.seekTo((mp2.currentPosition - 250).coerceAtLeast(0)) }
                delay(125)
            }
        } else {
            setPlayerSpeed(mp, 1f)
        }
    }
    // v1.1.66 (richieste di Ale): barra del player COMPOSE al posto del
    // MediaController di Android (una finestra separata che si posizionava
    // a caso in mezzo allo schermo) e video MUTO quando il telefono e'
    // in silenzioso/vibrazione
    // v1.1.70 (richiesta di Ale, URLATA: "la barra compare la prima volta
    // ma poi non compare piu'"): il tap che mostrava/nascondeva la barra era
    // su un OnTouchListener della TextureView che restituiva FALSE: Android
    // non le consegnava MAI l'ACTION_UP, quindi dopo la prima (auto)nascosta
    // il tap non faceva piu' niente. Ora il tap e' un vero detectTapGestures
    // di Compose e controlsVisible vive nel genitore: risponde SEMPRE.
    var isPlaying by remember(path) { mutableStateOf(true) }
    var posMs by remember(path) { mutableStateOf(0) }
    var durMs by remember(path) { mutableStateOf(0) }
    var muted by remember(path) { mutableStateOf(false) }
    // posizione/durata/stato letti dal player per la barra
    LaunchedEffect(path, isVideo) {
        if (!isVideo) return@LaunchedEffect
        while (true) {
            val mp = playerRef
            if (mp != null) {
                posMs = runCatching { mp.currentPosition }.getOrDefault(0)
                val d = runCatching { mp.duration }.getOrDefault(0)
                if (d > 0) durMs = d
                isPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
            }
            delay(250)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { pageSize = it.size }
            // v1.1.60: pressione TENUTA sul lato destro/sinistro del video
            .pointerInput(path, isVideo) {
                if (!isVideo) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val sideRight = down.position.x > size.width / 2f
                    val slop = 8.dp.toPx()
                    var aborted = false
                    // v1.1.73 (richiesta di Ale): finestra del 2x a 450ms
                    val held = withTimeoutOrNull(450L) {
                        while (true) {
                            val e = awaitPointerEvent()
                            // FIX v1.1.64 (Ale): secondo dito = pizzico, il 2x
                            // non deve partire mentre si zooma
                            if (e.changes.count { it.pressed } > 1) {
                                aborted = true
                                break
                            }
                            val c = e.changes.firstOrNull { it.id == down.id }
                            if (c == null || !c.pressed) {
                                aborted = true
                                break
                            }
                            if ((c.position - down.position).getDistance() > slop) {
                                aborted = true
                                break
                            }
                        }
                    } == null
                    if (!held || aborted) return@awaitEachGesture
                    holdSide = if (sideRight) 2 else 1
                    onHold2x(true)
                    // v1.1.73 (richiesta di Ale): una volta partito, il 2x e'
                    // ATTACCATO al dito finche' non lo alzi: muovere il dito
                    // NON lo stacca e NON sposta il video (i movimenti li
                    // consumo io, il pan non vede niente). Si stacca solo col
                    // dito alzato o col secondo dito (pizzico).
                    // v1.2.20 (fix di Ale, URLATO e giusto): QUI c'era un
                    // withTimeoutOrNull(3000L): col dito FERMO non arrivano
                    // eventi, dopo 3 secondi il timeout spegneva il 2x e
                    // RIARMAVA il dismiss mentre il dito era ancora giu':
                    // il minimo movimento verticale e la foto si chiudeva.
                    // Ora il loop aspetta il prossimo evento SENZA limite:
                    // il 2x resta attaccato al dito finche' non lo alzi o
                    // non arriva il secondo dito (pizzico). Nessun evento =
                    // nessun problema: resta sospeso e il 2x NON si stacca.
                    while (true) {
                        val e = awaitPointerEvent()
                        // FIX v1.1.64 (Ale): se arriva il secondo dito il 2x
                        // si ferma subito (si sta zoomando)
                        if (e.changes.count { it.pressed } > 1) break
                        val c = e.changes.firstOrNull { it.id == down.id }
                        if (c == null || !c.pressed) break
                        e.changes.forEach { it.consume() }
                    }
                    holdSide = 0
                    onHold2x(false)
                }
            }
            .pointerInput(path) {
                // FIX v1.1.28 (richiesta di Ale: "se clicco 1 volta sulla
                // foto ovunque si chiude... non va bene"): il tap semplice
                // NON chiude piu' niente. Si chiude con il tasto Chiudi, il
                // tasto indietro o trascinando la foto verso il basso.
                detectTapGestures(
                    // v1.1.73 (richiesta di Ale): 1 tap = fade di TUTTE le
                    // scritte (contatore, Scarica/Chiudi, barra del player e
                    // barra di sistema), su FOTO e VIDEO, zoomati o no
                    onTap = { onToggleControls() },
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
                                // v1.1.73: col 2x attivo il video NON si sposta
                                // (il gesto del 2x consuma i movimenti: qui
                                // c'e' la doppia sicurezza)
                                if (holdSide == 0 && onOneFinger(delta, size) && moved > slop) {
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
            // FIX v1.1.64 (richieste di Ale): VideoView non supporta la
            // velocita' di riproduzione, quindi il motore video passa a
            // MediaPlayer + TextureView: il 2x tenuto premuto e' la velocita'
            // VERA del player, il video va fluido e a fine video ricomincia
            // da capo (loop) restando alla velocita' corrente
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offsetX,
                        translationY = offsetY
                    )
                    .onGloballyPositioned { onContentSize(it.size) },
                factory = { ctx ->
                    AspectVideoView(ctx).apply {
                        val player = MediaPlayer()
                        playerRef = player
                        // v1.1.66 (richiesta di Ale): telefono in silenzioso
                        // o vibrazione = il video parte MUTO, icona speaker
                        // barrata in alto a destra (un tap e torna l'audio)
                        val audioMgr = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as? AudioManager
                        if (audioMgr != null && audioMgr.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                            muted = true
                            runCatching { player.setVolume(0f, 0f) }
                        }
                        surfaceTextureListener =
                            object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    st: SurfaceTexture,
                                    w: Int,
                                    h: Int
                                ) {
                                    runCatching { player.setSurface(Surface(st)) }
                                }

                                override fun onSurfaceTextureDestroyed(
                                    st: SurfaceTexture
                                ): Boolean = true

                                override fun onSurfaceTextureSizeChanged(
                                    st: SurfaceTexture,
                                    w: Int,
                                    h: Int
                                ) {
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                }
                            }
                        runCatching {
                            player.setDataSource(path)
                            player.isLooping = true
                            player.setScreenOnWhilePlaying(true)
                            player.setOnVideoSizeChangedListener { _, vw, vh ->
                                if (vw > 0 && vh > 0) {
                                    videoAspect = vw.toFloat() / vh.toFloat()
                                    post { requestLayout() }
                                }
                            }
                            player.prepareAsync()
                            // v1.2.22: il player parte SOLO se questa pagina e'
                            // quella sullo schermo: prima partiva appena il
                            // pager componeva la pagina vicina (audio in
                            // anticipo di una pagina)
                            player.setOnPreparedListener { if (isCurrentNow.value) it.start() }
                        }
                        // v1.1.70: il tap che mostra/nasconde la barra del
                        // player ora e' un detectTapGestures di Compose (nella
                        // pagina): questo listener della TextureView restituiva
                        // false e non riceveva MAI l'ACTION_UP, quindi dopo la
                        // prima scomparsa la barra non tornava piu'. Via.
                    }
                }
            )
            // FIX v1.1.26: quando la pagina esce dallo schermo (swipe o
            // chiusura) il video si FERMA, non continua a girare in sottofondo
            // FIX v1.2.3 (ANR delle 23:09 e 23:11): stop() e release() sono
            // chiamate native BLOCCANTI (smontano il decoder video): sul
            // thread dell'interfaccia congelavano l'app appena swipavi via
            // da un video. Ora il teardown gira su un thread in background.
            DisposableEffect(path) {
                onDispose {
                    val mp = playerRef
                    if (mp != null) {
                        playerRef = null
                        Thread {
                            runCatching { mp.stop() }
                            runCatching { mp.release() }
                        }.start()
                    }
                }
            }
            // v1.2.22: cambio pagina = start/pause: il video riparte quando
            // DIVENTA la pagina corrente e si mette in pausa appena la swipi
            // via (comportamento v1.1.26, ora senza audio in anticipo)
            LaunchedEffect(isCurrent) {
                val mp = playerRef
                if (mp != null) {
                    runCatching {
                        if (isCurrent) {
                            if (!mp.isPlaying) mp.start()
                        } else {
                            mp.pause()
                        }
                    }
                }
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
        // v1.1.66 (richiesta di Ale): telefono silenzioso = video partito
        // muto, icona speaker barrata, un tap e torna l'audio
        if (isVideo && muted) {
            IconButton(
                onClick = {
                    muted = false
                    runCatching { playerRef?.setVolume(1f, 1f) }
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 40.dp, end = 12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x88000000))
            ) {
                Icon(
                    Icons.Filled.VolumeOff,
                    contentDescription = null,
                    tint = Color.White
                )
            }
        }
        // v1.1.70 (richiesta di Ale, URLATA: "DEVE STARE PROPRIO A FILO
        // DELLO SCHERMO"): barra del player INCOLLATA al bordo inferiore,
        // tutta larghezza, niente angoli tondi ne' margini; i bottoni
        // Scarica/Chiudi salgono sopra quando c'e'. Ogni tocco (play/pausa,
        // seekbar col dito) rinnova i 3 secondi: non sparisce piu' mentre
        // la stai usando.
        if (isVideo) {
            // v1.1.73: la barra del player va in fade col tap come tutto il resto
            // v1.1.74 (bug di Ale: "nei video la barra e' al centro dello
            // schermo"): il Box della pagina video ha contentAlignment =
            // Center, quindi l'AnimatedVisibility SENZA align finiva al centro
            // (l'align scritto DENTRO, sulla Row, non vale: la Row non e' figlia
            // diretta del Box). L'align va sul modifier di AnimatedVisibility
            AnimatedVisibility(
                visible = controlsVisible,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .background(Color(0x88000000))
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        onControlsAlive()
                        val mp = playerRef ?: return@IconButton
                        runCatching {
                            if (mp.isPlaying) mp.pause() else mp.start()
                        }
                    }
                ) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = Color.White
                    )
                }
                Text(
                    formatMs(posMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall
                )
                Slider(
                    value = if (durMs > 0) posMs.toFloat() / durMs else 0f,
                    onValueChange = { f ->
                        onControlsAlive()
                        val mp = playerRef
                        if (mp != null && durMs > 0) {
                            runCatching { mp.seekTo((f * durMs).toInt()) }
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
                Text(
                    formatMs(durMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            }
        }
    }
}

/**
 * v1.1.25: barra pulsanti affiancati in basso al centro del viewer
 * (Scarica + Chiudi), come richiesta di Ale per la foto grande.
 * Il modifier con align(BottomCenter) lo passa il chiamante dentro il Box.
 */
@Composable
private fun ViewerButtons(
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit,
    onDownload: (() -> Unit)?,
    bottomExtra: androidx.compose.ui.unit.Dp = 0.dp,
    onRendi4k: (() -> Unit)? = null,
    busy4k: Boolean = false
) {
    Row(
        modifier = modifier
            .padding(bottom = 28.dp + bottomExtra)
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
        // v1.2.0 (richiesta di Ale): Rendi 4K accanto a Scarica/Chiudi,
        // solo se il telefono e' compatibile
        if (onRendi4k != null) {
            TextButton(onClick = onRendi4k, enabled = !busy4k) {
                Icon(
                    Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = Color.White
                )
                Text(if (busy4k) "4K..." else "Rendi 4K", color = Color.White)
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
 * FIX v1.1.64 (richieste di Ale): i bordi VERI della foto/video restano
 * incollati ai bordi del telefono: sopra, destra e sinistra si fermano al
 * bordo dello schermo; sotto il limite e' il bordo ALTO della barra
 * Scarica/Chiudi, cosi' i bottoni non finiscono mai sopra la parte bassa
 * della foto. Se la foto e' piu' piccola dello schermo su un asse resta
 * centrata su quell'asse.
 */
private fun clampOffset(
    s: Float,
    ox: Float,
    oy: Float,
    page: IntSize,
    content: IntSize,
    barTotalPx: Float
): Offset {
    if (page.width <= 0 || page.height <= 0 || s <= 1f) return Offset.Zero
    val cw = if (content.width > 0) content.width.toFloat() else page.width.toFloat()
    val ch = if (content.height > 0) content.height.toFloat() else page.height.toFloat()
    val sw = cw * s
    val sh = ch * s
    // sinistra/destra: bordi veri della foto incollati ai lati dello schermo
    val nx = if (sw >= page.width) {
        val maxX = (sw - page.width) / 2f
        ox.coerceIn(-maxX, maxX)
    } else {
        0f
    }
    // sopra: incollato al bordo dello schermo; sotto: il limite e' la barra
    val barTotal = if (barTotalPx > 0f) barTotalPx else 0f
    val ny = if (sh >= page.height - barTotal) {
        val upperY = sh / 2f - page.height / 2f
        val lowerY = page.height / 2f - barTotal - sh / 2f
        oy.coerceIn(lowerY, upperY)
    } else {
        0f
    }
    return Offset(nx, ny)
}

/**
 * FIX v1.1.64: velocita' di riproduzione del player (2x tenuto premuto).
 * Serve API 23+: sotto, il 2x non fa niente.
 */
private fun setPlayerSpeed(mp: MediaPlayer, speed: Float) {
    if (android.os.Build.VERSION.SDK_INT >= 23) {
        runCatching { mp.setPlaybackParams(mp.playbackParams.setSpeed(speed)) }
    }
}

private fun playerSpeed(mp: MediaPlayer): Float =
    if (android.os.Build.VERSION.SDK_INT >= 23) {
        runCatching { mp.playbackParams.speed }.getOrDefault(1f)
    } else {
        1f
    }

/**
 * FIX v1.1.64 (richiesta di Ale): TextureView che si dimensiona sul rapporto
 * d'aspetto VERO del video (come faceva VideoView): il video riempie la
 * larghezza e l'altezza segue il formato.
 */
private class AspectVideoView(ctx: android.content.Context) : TextureView(ctx) {
    var videoAspect = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (videoAspect <= 0f) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val availW = android.view.View.MeasureSpec.getSize(widthMeasureSpec)
        val availH = android.view.View.MeasureSpec.getSize(heightMeasureSpec)
        var w = availW
        var h = (w / videoAspect).toInt().coerceAtLeast(1)
        if (availH > 0 && h > availH) {
            h = availH
            w = (h * videoAspect).toInt().coerceAtLeast(1)
        }
        setMeasuredDimension(w, h)
    }
}

/**
 * v1.1.66: tempo in formato m:ss per la barra del player.
 */
private fun formatMs(ms: Int): String {
    val totSec = ms / 1000
    val m = totSec / 60
    val s = totSec % 60
    return m.toString() + ":" + s.toString().padStart(2, '0')
}

/**
 * v1.2.21: disegna una bitmap NOSTRA con la matematica Fit (la stessa di
 * ContentScale.Fit) dentro il riquadro, SENZA passare da Coil. Serve per
 * l'overlay del 4K: il renderEffect dell'onda deforma il contenuto del
 * layer, e il contenuto adesso e' questa bitmap disegnata da noi.
 */
private fun DrawScope.drawFit(bmp: android.graphics.Bitmap?) {
    if (bmp == null) return
    val iw = bmp.width.toFloat()
    val ih = bmp.height.toFloat()
    if (iw <= 0f || ih <= 0f) return
    val scale = minOf(size.width / iw, size.height / ih)
    val dw = iw * scale
    val dh = ih * scale
    drawImage(
        image = bmp.asImageBitmap(),
        dstOffset = IntOffset(((size.width - dw) / 2f).toInt(), ((size.height - dh) / 2f).toInt()),
        dstSize = IntSize(dw.toInt().coerceAtLeast(1), dh.toInt().coerceAtLeast(1)),
        filterQuality = FilterQuality.High
    )
}

/**
 * v1.2.21: decodifica leggera (inSampleSize fino a maxSide sul lato piu'
 * lungo) per l'overlay del 4K: niente Coil, niente stato da aspettare,
 * appena la bitmap e' pronta il layer la disegna e l'onda si accende.
 */
private fun decodeSampled(path: String, maxSide: Int): android.graphics.Bitmap? {
    return runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        android.graphics.BitmapFactory.decodeFile(path, opts)
    }.getOrNull()
}
