package com.socialgrab.app.upscale

import android.graphics.Bitmap

/**
 * v1.2.0: bridge verso il motore nativo ncnn (libreria sg_upscale, Vulkan).
 * Se la libreria nativa non carica, [available] risponde false e l'app va
 * avanti senza il pulsante 4K invece di crashare.
 */
object UpscaleNative {
    private var loaded = false

    // FIX v1.2.2 (crash di Ale): il check GPU viene fatto UNA volta sola e
    // sotto lock: interrogare il driver Vulkan a raffica (o da piu' thread
    // insieme) congelava il thread che lo chiamava
    @Volatile
    private var gpuOk: Boolean? = null

    val available: Boolean
        get() = runCatching { load(); checkGpu() }.getOrDefault(false)

    @Synchronized
    private fun load() {
        if (!loaded) {
            System.loadLibrary("sg_upscale")
            loaded = true
        }
    }

    @Synchronized
    private fun checkGpu(): Boolean {
        val cached = gpuOk
        if (cached != null) return cached
        // v1.2.19: PRIMA di toccare Vulkan parte il processo isolato del
        // deblur (fork). Va chiamato qui perche' questo e' il primo punto
        // in cui il padre inizializza Vulkan: dopo non si puo' piu' fare
        // (un fork erediterebbe handle non validi). Se il fork fallisce
        // NON si nasconde il pulsante 4K: il deblur dira' la sua nel log.
        runCatching { nativeInitDeblurServer() }
        val ok = vulkanOk()
        gpuOk = ok
        return ok
    }

    /**
     * v1.2.19: crea il processo figlio isolato che esegue il deblur NAFNet
     * (il padre non esegue MAI NAFNet: il suo Vulkan resta vergine per il
     * 4x, che era la sola topologia storicamente funzionante).
     */
    external fun nativeInitDeblurServer(): Boolean

    /** true se la GPU ha una coda Vulkan utilizzabile da ncnn. */
    external fun vulkanOk(): Boolean

    /** Carica il modello 4x-UltraSharp (param + bin) dai file scaricati. */
    external fun loadModel(paramPath: String, binPath: String): Boolean

    /**
     * Upscale 4x della bitmap: [bitmapIn] w*h RGBA, [bitmapOut] gia' creata
     * a w*4 x h*4 RGBA. Elabora a tile di [tilesize] con prepadding di
     * [prepadding] pixel replicati ai bordi (10 per 4x-UltraSharp).
     */
    external fun upscaleBitmap(
        bitmapIn: Bitmap,
        bitmapOut: Bitmap,
        tilesize: Int,
        prepadding: Int
    ): Boolean

    /**
     * v1.2.20 (IL FIX DECISIVO del 4K che moriva con vkQueueSubmit -4):
     * l'upscale 4x gira NEL PROCESSO ISOLATO, come il deblur. Il padre non
     * tocca MAI Vulkan per l'inferenza: un reset del driver Adreno (che
     * ammazza i device di TUTTI i processi) non puo' piu' uccidere il 4x
     * perche' nel padre non c'e' piu' un device. Il risultato 4x (fino a
     * 256 MB RGBA) non sta nell'arena condivisa: il processo isolato lo
     * scrive su [outPath] e il padre lo copia nel bitmap e cancella il file.
     */
    external fun upscaleBitmapIsolated(
        bitmapIn: Bitmap,
        bitmapOut: Bitmap,
        tilesize: Int,
        prepadding: Int,
        outPath: String
    ): Boolean

    /** v1.2.6: modello deblur NAFNet (param + bin), se la CI l'ha impacchettato. */
    external fun loadDeblur(paramPath: String, binPath: String): Boolean

    /**
     * v1.2.10: motivo per cui il deblur non e' disponibile (crash di ncnn
     * durante il caricamento, rifiuto di ncnn ecc.): finisce nel dialog
     * che chiede ad Ale se continuare senza deblur.
     */
    fun deblurFailReason(): String =
        runCatching { load(); nativeDeblurFailReason() }.getOrDefault("motivo sconosciuto")

    private external fun nativeDeblurFailReason(): String

    /**
     * v1.2.13: motivo dell'ultimo fallimento dell'UPSCALE (stesso trucco
     * del deblur): quando l'upscale muore, il log di Ale dice COSA ha
     * risposto ncnn, non piu' "fallita" e basta.
     */
    fun upscaleFailReason(): String =
        runCatching { load(); nativeUpscaleFailReason() }.getOrDefault("motivo sconosciuto")

    private external fun nativeUpscaleFailReason(): String

    /**
     * v1.2.6: deblur NAFNet a dimensione fissa: [bitmapOut] gia' creata
     * grande quanto [bitmapIn]. Tile da 192 con prepadding 32.
     */
    external fun deblurBitmap(
        bitmapIn: Bitmap,
        bitmapOut: Bitmap,
        tilesize: Int,
        prepadding: Int
    ): Boolean

    /** v1.2.6: micro-contrasto finale (unsharp + saturazione leggera), in-place. */
    external fun microcontrastBitmap(bitmap: Bitmap): Boolean

    /**
     * v1.2.12 (fix del log di Capodanno): butta lo stato del deblur IN
     * MEMORIA (non i file): dopo un fallimento il dialog "Deblur pronto"
     * era una bugia (il nativo diceva "gia' caricato" mentre il motore era
     * morto e falliva in 20 ms). La prossima richiesta ricarica DAVVERO.
     */
    fun invalidateDeblur() {
        runCatching {
            load()
            nativeInvalidateDeblur()
        }
    }

    private external fun nativeInvalidateDeblur()

    /**
     * v1.2.12: dopo un fallimento dell'upscale anche il modello 4x si
     * ricarica alla prossima richiesta, invece di fallire all'istante per
     * sempre fino al riavvio.
     */
    fun invalidateModel() {
        runCatching {
            load()
            nativeInvalidateModel()
        }
    }

    private external fun nativeInvalidateModel()

    /**
     * v1.2.14 (ordine di Ale): pulizia memoria TOTALE della GPU: butta le
     * due Net, il device Vulkan intero e le cache di ncnn (che da sole non
     * restituiscono MAI la memoria). L'app la chiama dopo OGNI operazione
     * del 4K (deblur, upscale, salvataggio), riuscita o fallita: la
     * memoria torna al telefono, la prossima operazione riparte pulita.
     */
    fun cleanupGpu(): Boolean =
        runCatching { load(); nativeCleanupGpu() }.getOrDefault(false)

    private external fun nativeCleanupGpu(): Boolean

    /** Avanzamento 0..1 dell'upscale in corso. */
    external fun progress(): Float

    /**
     * v1.2.5: dice alla libreria nativa dove scrivere il rapporto se il
     * motore C++ cresta (SIGSEGV ecc.): i crash nativi non passano dal
     * CrashHandler Java e senza questo restano invisibili (l'app muore e
     * nel log non resta niente). Carica la libreria se serve.
     */
    fun setCrashReportPath(path: String) {
        runCatching {
            load()
            nativeSetCrashReportPath(path)
        }
    }

    private external fun nativeSetCrashReportPath(path: String)

    /**
     * v1.2.17: dice alla libreria nativa dove sta il file di log dell'app:
     * da qui in poi TUTTI i messaggi di ncnn (errori Vulkan, "out of
     * compute queue", "vkQueueSubmit failed", errori dei layer) e del
     * motore nativo finiscono nel log che Ale esporta, con prefisso
     * [NCNN]/[RENDI4K]. Fino ad oggi l'errore vero di ncnn andava solo
     * nel logcat di sistema e restava invisibile.
     */
    fun setNcnnLogPath(path: String) {
        runCatching {
            load()
            nativeSetNcnnLogPath(path)
        }
    }

    private external fun nativeSetNcnnLogPath(path: String)

    /**
     * v1.2.17: libera SOLO il deblur (pesi + allocator) senza toccare il
     * device Vulkan e senza toccare il modello 4x. Serve per il "Solo 4K":
     * l'upscale gira con la GPU tutta per se'.
     */
    fun freeDeblur() {
        runCatching {
            load()
            nativeFreeDeblur()
        }
    }

    private external fun nativeFreeDeblur()

    /**
     * v1.2.23 (richiesta di Ale): il nome della configurazione Vulkan che
     * il processo isolato sta provando ADESSO nella cascata del 4x (es.
     * "vulkan+fp32 tile 64 prepad 10"). Finisce sotto la percentuale nel
     * viewer: Ale vuole vedere SEMPRE quale config gira. Stringa vuota se
     * non c'e' niente in corso.
     */
    fun upscaleConfigName(): String =
        runCatching { load(); nativeUpscaleConfigName() }.getOrDefault("")

    private external fun nativeUpscaleConfigName(): String
}
