package com.socialgrab.app.ui.components

import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import java.io.File

/**
 * Visualizzatore DENTRO l'app (v1.1.17), condiviso da Home e Cronologia.
 * FIX: prima la Home apriva i file con app ESTERNE (intent ACTION_VIEW)
 * e se il telefono non aveva un handler il tap non faceva NIENTE (l'errore
 * veniva ingoiato da runCatching). Ora foto e video si vedono sempre,
 * direttamente nell'app.
 *
 * FIX v1.1.23 (richiesta di Ale: controlli che non fanno crashare): se il
 * file non esiste piu' (post vecchi con file cancellati), il viewer mostra
 * un messaggio chiaro invece di una finestra nera (e non tocca mai un file
 * inesistente).
 */

/** Foto a schermo intero: tap ovunque per chiudere. */
@Composable
fun PhotoViewerDialog(path: String, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // FIX v1.1.21 (richiesta di Ale): il tasto indietro e il gesto dal
        // bordo chiudono SEMPRE la foto aperta
        androidx.activity.compose.BackHandler { onDismiss() }
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black).clickable { onDismiss() },
            contentAlignment = Alignment.Center
        ) {
            if (File(path).exists()) {
                AsyncImage(
                    model = File(path),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            } else {
                // FIX v1.1.23: il file e' stato cancellato (post vecchi):
                // messaggio chiaro, niente schermo nero incomprensibile
                Text(
                    "File non trovato: potrebbe essere stato cancellato dal telefono",
                    color = Color.White,
                    modifier = Modifier.padding(24.dp)
                )
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd)
            ) { Text("Chiudi", color = Color.White) }
        }
    }
}

/** Player video DENTRO l'app (VideoView di sistema, zero dipendenze extra). */
@Composable
fun VideoPlayerDialog(path: String, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // FIX v1.1.21 (richiesta di Ale): il tasto indietro e il gesto dal
        // bordo chiudono SEMPRE il video aperto (e fermano la riproduzione)
        androidx.activity.compose.BackHandler { onDismiss() }
        var videoView by remember { mutableStateOf<VideoView?>(null) }
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (File(path).exists()) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoPath(path)
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setOnPreparedListener { player -> player.start() }
                            videoView = this
                        }
                    }
                )
            } else {
                // FIX v1.1.23: video cancellato: messaggio chiaro
                Text(
                    "Video non trovato: potrebbe essere stato cancellato dal telefono",
                    color = Color.White,
                    modifier = Modifier.padding(24.dp)
                )
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd)
            ) { Text("Chiudi", color = Color.White) }
        }
        DisposableEffect(path) {
            onDispose { runCatching { videoView?.stopPlayback() } }
        }
    }
}

/** Apre il viewer giusto in base all'estensione del file. */
@Composable
fun MediaViewerDialog(path: String, onDismiss: () -> Unit) {
    val isVideo = path.endsWith(".mp4", true) || path.endsWith(".webm", true)
    if (isVideo) {
        VideoPlayerDialog(path = path, onDismiss = onDismiss)
    } else {
        PhotoViewerDialog(path = path, onDismiss = onDismiss)
    }
}
