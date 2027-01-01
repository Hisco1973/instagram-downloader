package com.socialgrab.app.upscale

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.core.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * v1.2.0 (richiesta di Ale): motore "Rendi 4K".
 * Upscale 4x ON-DEVICE con la rete 4x-UltraSharp (la stessa "Nitidezza" di
 * Upscayl, NON quantizzata) via ncnn + Vulkan. v1.2.1 (richiesta di Ale): il
 * modello (33 MB) e' gia' DENTRO l'app (assets): nessun download, il 4K
 * funziona subito anche senza internet. La foto nitida viene salvata ACCANTO
 * all'originale come nome_4k.png.
 *
 * v1.2.6 (richiesta di Ale: "la catena doveva essere deblur > upscale > la
 * roba dei contrasti, perche' non c'e'?"): CATENA COMPLETA in tre fasi:
 * 1. DEBLUR NAFNet (recupera il dettaglio che la sfocatura si e' mangiata;
 *    il modello viene convertito in ncnn dalla CI e impacchettato negli
 *    assets: se manca, questa fase si salta da sola senza errori)
 * 2. UPSCALE 4x con 4x-UltraSharp (tile 128 + prepad 10)
 * 3. MICRO-CONTRASTO finale (unsharp a due raggi + saturazione leggera):
 *    il "pop" sui dettagli tipo i tacchetti della suola
 */
object UpscaleEngine {
    private const val TAG = "RENDI4K"
    private const val PARAM_FILE = "ultrasharp-4x.param"
    private const val BIN_FILE = "ultrasharp-4x.bin"
    private const val TILE = 128
    private const val PREPAD = 10
    // v1.2.6: modello deblur NAFNet (assets models/deblur)
    private const val DEBLUR_PARAM = "deblur.param"
    private const val DEBLUR_BIN = "deblur.bin"
    // v1.2.12: timbro dei modelli copiati: dentro la cartella di ogni modello
    // c'e' copied_for.txt col versionCode che l'ha copiato. Se non e' quello
    // di ADESSO la cartella si cancella e si ricopia (vedi refreshIfStale)
    private const val STAMP_FILE = "copied_for.txt"
    // v1.2.9: il NAFNet di opencv lavora a finestre TLSC da 384x384: sotto
    // quella dimensione il Pad dell'attenzione esplode (tensori a shape 0).
    // Quindi tile 256 + prepad 64 = 384 (l'upscale resta tile 128 + prepad 10)
    private const val TILE_DEBLUR = 256
    private const val PREPAD_DEBLUR = 64
    // FIX v1.2.2: 4 MP perche' l'uscita e' 16x i pixel: una foto da 12 MP
    // diventerebbe 192 MP = 768 MB di bitmap = OutOfMemory sicuro. Le foto
    // IG/Threads sono tutte sotto 4 MP, quindi non si perde niente
    private const val MAX_MP = 4_000_000L

    /** Esito del controllo compatibilita' del telefono (per il pulsante e per le Impostazioni). */
    data class CompatReport(
        val compatible: Boolean,
        val model: String,
        val soc: String,
        val ramGb: Float,
        val vulkan: Boolean,
        val arm64: Boolean,
        val reasons: List<String>
    )

    /**
     * Regole: CPU arm64-v8a, almeno 5 GB di RAM, GPU con Vulkan usabile da
     * ncnn. Chi non passa NON vede il pulsante "Rendi 4K" nel viewer.
     */
    // FIX v1.2.2 (crash di Ale, ANR alle 21:59): il check tocca il codice
    // nativo (libreria ~30 MB + enumerazione GPU Vulkan): fatto sul thread
    // dell'interfaccia a OGNI apertura del viewer congelava la UI. Ora il
    // risultato resta CACHATO nel processo: calcolato UNA volta sola, mai
    // due thread insieme, e mai piu' sul thread dell'interfaccia.
    @Volatile
    private var cachedCompat: CompatReport? = null

    fun compat(context: Context): CompatReport {
        cachedCompat?.let { return it }
        return synchronized(this) {
            cachedCompat?.let { return it }
            val app = context.applicationContext
            val arm64 = Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            val ramGb = if (mem.totalMem > 0) mem.totalMem / 1024f / 1024f / 1024f else 0f
            val vulkanFeature = runCatching {
                app.packageManager.hasSystemFeature("android.hardware.vulkan.version") ||
                    app.packageManager.hasSystemFeature("android.hardware.vulkan.compute")
            }.getOrDefault(false)
            val vulkan = vulkanFeature && UpscaleNative.available
            val soc = if (Build.VERSION.SDK_INT >= 31) {
                Build.SOC_MODEL ?: ""
            } else {
                Build.HARDWARE ?: ""
            }
            val reasons = mutableListOf<String>()
            if (!arm64) reasons.add("CPU ARM 64 bit necessaria (trovata: ${Build.SUPPORTED_ABIS.joinToString()})")
            if (ramGb in 0f..5f) reasons.add("servono almeno 5 GB di RAM (trovati: ${"%.1f".format(ramGb)} GB)")
            if (!vulkan) reasons.add("GPU senza Vulkan utilizzabile dal motore 4K")
            val model = Build.MODEL ?: "?"
            val report = CompatReport(reasons.isEmpty(), model, soc, ramGb, vulkan, arm64, reasons)
            AppLogger.log(TAG, "compat: model=$model soc=$soc ram=${"%.1f".format(ramGb)}GB vulkan=$vulkan arm64=$arm64 ok=${reasons.isEmpty()} (cachato: non lo ricalcolo piu')")
            cachedCompat = report
            report
        }
    }

    /** Avanzamento 0..1 della fase in corso (letto dal nativo). */
    fun progress(): Float = runCatching { UpscaleNative.progress() }.getOrDefault(0f)

    /**
     * v1.2.1 (richiesta di Ale): il modello e' gia' DENTRO l'APK (assets
     * models/4k): la prima volta lo copia nella memoria interna dell'app
     * (33 MB, un secondo), ZERO download da internet. Torna il file .param
     * pronto per ncnn; null se non e' riuscito.
     */
    fun ensureModel(context: Context): File? {
        val dir = File(context.filesDir, "models/4k")
        // v1.2.12 (fix deblur, LA RADICE): mai riusare file copiati da una
        // versione precedente dell'app
        refreshIfStale(dir)
        if (!dir.exists()) dir.mkdirs()
        val param = File(dir, PARAM_FILE)
        val bin = File(dir, BIN_FILE)
        return try {
            if (!param.exists() || param.length() < 100_000L) {
                copyAsset(context, "models/4k/$PARAM_FILE", param)
            }
            if (!bin.exists() || bin.length() < 1_000_000L) {
                copyAsset(context, "models/4k/$BIN_FILE", bin)
            }
            if (param.exists() && bin.exists()) {
                File(dir, STAMP_FILE).writeText(BuildConfig.VERSION_CODE.toString())
                param
            } else {
                null
            }
        } catch (e: Exception) {
            AppLogger.log(TAG, "ensureModel errore: ${e.message}")
            null
        }
    }

    /**
     * v1.2.6: modello DEBLUR NAFNet (convertito in ncnn dalla CI e messo
     * negli assets models/deblur). Se non c'e' (conversione fallita o build
     * senza) torna null e la catena del Rendi 4K salta il deblur senza
     * errori: mai un "Rendi 4K" bloccato per colpa del deblur.
     */
    fun ensureDeblur(context: Context): File? {
        val dir = File(context.filesDir, "models/deblur")
        // v1.2.12 (fix deblur, LA RADICE): la v1.2.10 trovava sul telefono
        // il deblur ROTTO copiato dalla v1.2.9 e non lo ricopiava: il
        // modello buono non e' mai arrivato. Ora non succede piu'
        refreshIfStale(dir)
        if (!dir.exists()) dir.mkdirs()
        val param = File(dir, DEBLUR_PARAM)
        val bin = File(dir, DEBLUR_BIN)
        return try {
            if (!param.exists() || param.length() < 500L) {
                copyAsset(context, "models/deblur/$DEBLUR_PARAM", param)
            }
            if (!bin.exists() || bin.length() < 100_000L) {
                copyAsset(context, "models/deblur/$DEBLUR_BIN", bin)
            }
            if (param.exists() && bin.exists()) {
                File(dir, STAMP_FILE).writeText(BuildConfig.VERSION_CODE.toString())
                param
            } else {
                null
            }
        } catch (e: Exception) {
            AppLogger.log(TAG, "deblur non presente nel pacchetto: ${e.message}")
            null
        }
    }

    private fun copyAsset(context: Context, assetPath: String, dest: File) {
        AppLogger.log(TAG, "copio il modello dal pacchetto app: $assetPath")
        dest.parentFile?.mkdirs()
        val tmp = File(dest.absolutePath + ".part")
        context.assets.open(assetPath).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (tmp.length() < 1000L) throw IllegalStateException("asset vuoto")
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) throw IllegalStateException("rinomina fallita")
    }

    /**
     * v1.2.12 (fix deblur, LA RADICE del crash identico alla v1.2.9): i file
     * dei modelli copiati da una versione PRECEDENTE dell'app non si usano
     * MAI. La v1.2.10 trovava sul telefono il deblur rotto copiato dalla
     * v1.2.9 e se lo teneva ("se esiste non lo ricopio"): il modello buono,
     * quello verificato in CI, non e' mai arrivato sul telefono. Il timbro
     * copied_for.txt dice con quale versionCode sono stati copiati i file:
     * se non e' quello di ADESSO, la cartella si cancella e tutto si
     * ricopia dal pacchetto a ogni aggiornamento.
     */
    private fun refreshIfStale(dir: File) {
        if (!dir.exists()) return
        val stamp = File(dir, STAMP_FILE)
        val want = BuildConfig.VERSION_CODE.toString()
        val has = runCatching { stamp.readText().trim() }.getOrNull()
        if (has != want) {
            AppLogger.log(TAG, "modelli in ${dir.name} copiati da una versione vecchia ($has): li ricopio dal pacchetto")
            dir.deleteRecursively()
        }
    }

    /**
     * v1.2.12 (ordine di Ale, URLATO): a OGNI crash o fallimento del deblur
     * i file del modello si CANCELLANO: alla prossima prova si ricaricano
     * dal pacchetto. Mai ripresentare a ncnn un file che l'ha fatta
     * crashare.
     */
    private fun wipeDeblurModel(context: Context) {
        val dir = File(context.filesDir, "models/deblur")
        if (dir.exists()) {
            dir.deleteRecursively()
            AppLogger.log(TAG, "deblur fallito: cancello i file del modello, la prossima prova lo ricopia dal pacchetto")
        }
        // v1.2.12 (fix del log di Capodanno: "dice pronto ma poi si
        // blocca"): si butta ANCHE lo stato in memoria del nativo: prima i
        // file si cancellavano ma g_debLoaded restava true e il "Deblur
        // pronto" della volta dopo era una bugia (fallimento istantaneo)
        UpscaleNative.invalidateDeblur()
    }

    /**
     * RENDI 4K di una foto, v1.2.6 CATENA COMPLETA: deblur -> upscale 4x ->
     * micro-contrasto, poi salvataggio accanto all'originale (nome_4k.png).
     * Torna il file creato o null.
     */
    suspend fun rendi4k(
        context: Context,
        photoPath: String,
        onStatus: (String) -> Unit = {},
        // v1.2.10 (richiesta di Ale, urlata a ragione): se il deblur e'
        // morto NON si va avanti in silenzio: l'app chiede e decide Ale.
        // false = annulla tutto il 4K
        chiediSenzaDeblur: suspend (String) -> Boolean = { false },
        // v1.2.12 (richiesta di Ale): la dialog del deblur esce SEMPRE,
        // anche quando CARICA. true = tutto compreso (deblur + upscale +
        // micro-contrasto), false = solo 4K senza deblur
        chiediConDeblur: suspend () -> Boolean = { true }
    ): File? {
        // v1.2.14 (ordine di Ale, 01/01/2027: "ad ogni operazione pulisce
        // tutto quello che mette in memoria, se fallisce pulisce lo
        // stesso, se riesce pulisce LO STESSO"): OGNI uscita dal 4K, buona
        // o cattiva, restituisce TUTTA la memoria GPU al telefono: le Net,
        // il device Vulkan intero e le cache di ncnn (che da sole NON
        // restituiscono mai niente: era questo che ammazzava l'upscale al
        // primo tile nel log dell'01/01). La prossima operazione, l'altra
        // foto e le altre app trovano il telefono pulito.
        val result = withContext(Dispatchers.Default) {
            rendi4kBody(context, photoPath, onStatus, chiediSenzaDeblur, chiediConDeblur)
        }
        runCatching { UpscaleNative.cleanupGpu() }
        AppLogger.log(TAG, "pulizia GPU di fine 4K (riuscito=" + (result != null) + "): memoria restituita al telefono")
        return result
    }

    private suspend fun rendi4kBody(
        context: Context,
        photoPath: String,
        onStatus: (String) -> Unit,
        chiediSenzaDeblur: suspend (String) -> Boolean,
        chiediConDeblur: suspend () -> Boolean
    ): File? = withContext(Dispatchers.Default) {
        val report = compat(context)
        if (!report.compatible) {
            onStatus("Telefono non compatibile col 4K: ${report.reasons.joinToString("; ")}")
            return@withContext null
        }
        // termoguardia: se il telefono sta gia' bollendo non si parte
        val temp = batteryTempC(context)
        if (temp > 43f) {
            onStatus("Telefono troppo caldo (${temp.toInt()} gradi): riprova tra un po'")
            return@withContext null
        }
        // v1.2.14 (ordine di Ale: "l'ho tolto perche' era troppo lento"):
        // il RIPASSO e' CANCELLATO. Rifare il deblur su una foto gia' 4K
        // (16x i pixel della foto originale) durava decine di minuti: su
        // una _4k non si rifà NIENTE, si dice solo che e' gia' 4K
        if (File(photoPath).nameWithoutExtension.contains("_4k")) {
            AppLogger.log(TAG, "foto gia' 4K: niente da rifare (ripasso tolto, ordine di Ale)")
            onStatus("Questa foto e' gia' 4K")
            return@withContext null
        }
        onStatus("Preparo i modelli...")
        val param = withContext(Dispatchers.IO) { ensureModel(context) }
        if (param == null) {
            onStatus("Modello 4K non pronto (vedi log)")
            return@withContext null
        }
        val bin = File(param.parentFile, BIN_FILE)
        if (!runCatching { UpscaleNative.loadModel(param.absolutePath, bin.absolutePath) }.getOrDefault(false)) {
            // v1.2.13: il motivo ESATTO del nativo finisce nel log e a
            // schermo: il "modello non caricato" delle riprove del log
            // di Capodanno non diceva un cazzo di cosa fosse successo
            val motivoLoad = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
            AppLogger.log(TAG, "motore 4K non pronto: $motivoLoad")
            onStatus("Motore 4K non pronto: $motivoLoad")
            return@withContext null
        }
        // v1.2.10 (richiesta di Ale: "se il deblur non parte deve dirmelo,
        // decido io se continuare"): il deblur morto NON si salta in
        // silenzio. L'app si ferma e chiede: continuare con upscale +
        // micro-contrasto o annullare tutto. Solo Ale decide.
        var deblurReady = false
        val dparam = withContext(Dispatchers.IO) { ensureDeblur(context) }
        if (dparam != null) {
            val dbin = File(dparam.parentFile, DEBLUR_BIN)
            deblurReady = runCatching { UpscaleNative.loadDeblur(dparam.absolutePath, dbin.absolutePath) }.getOrDefault(false)
        }
        if (!deblurReady) {
            // v1.2.12 (ordine di Ale): a OGNI fallimento del deblur i file
            // del modello si CANCELLANO: la prossima prova riparte dai file
            // del PACCHETTO, mai riusare un file che ha fatto crashare ncnn
            withContext(Dispatchers.IO) { wipeDeblurModel(context) }
        }
        // v1.2.12 (richiesta di Ale): la dialog esce SEMPRE, anche quando il
        // deblur CARICA: "Deblur pronto" con Tutto compreso o Solo 4K.
        var solo4kScelto = false
        if (deblurReady && !chiediConDeblur()) {
            deblurReady = false
            solo4kScelto = true
            AppLogger.log(TAG, "Ale ha scelto SOLO 4K: niente deblur in questa passata")
        }
        // il pezzo di catena che resta se il deblur salta
        val restoCatena = "upscale 4x + micro-contrasto"
        if (deblurReady) {
            AppLogger.log(TAG, "deblur NAFNet attivo: catena completa deblur -> upscale -> micro-contrasto")
        } else if (solo4kScelto) {
            AppLogger.log(TAG, "catena senza deblur per scelta di Ale: upscale -> micro-contrasto")
        } else {
            val motivo = if (dparam != null) {
                runCatching { UpscaleNative.deblurFailReason() }.getOrDefault("caricamento non riuscito")
            } else {
                "modello deblur non presente nel pacchetto"
            }
            AppLogger.log(TAG, "deblur NON disponibile: " + motivo)
            val continua = chiediSenzaDeblur(
                "Il deblur non funziona (" + motivo + ").\n\nContinuo lo stesso con $restoCatena?"
            )
            if (!continua) {
                AppLogger.log(TAG, "4K annullato da Ale: il deblur non c'e', niente catena")
                onStatus("4K annullato: il deblur non è disponibile")
                return@withContext null
            }
            AppLogger.log(TAG, "Ale ha deciso: continuo SENZA deblur (catena upscale -> micro-contrasto)")
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        // FIX v1.2.2: lettura blindata (runCatching prende anche gli Error,
        // quindi un OutOfMemory qui non ammazza piu' l'app)
        val src = runCatching { BitmapFactory.decodeFile(photoPath, opts) }.getOrNull()
        if (src == null) {
            onStatus("Non riesco a leggere la foto")
            return@withContext null
        }
        val mp = src.width.toLong() * src.height.toLong()
        if (mp > MAX_MP) {
            src.recycle()
            onStatus("Foto troppo grande per il 4K (${mp / 1_000_000} MP, max 4)")
            return@withContext null
        }
        AppLogger.log(TAG, "rendi4k: ${src.width}x${src.height} -> ${src.width * 4}x${src.height * 4} (deblur=$deblurReady)")
        // FASE 1/3: deblur NAFNet (stessa dimensione)
        var work: Bitmap = src
        var deb: Bitmap? = null
        if (deblurReady) {
            onStatus("Deblur: recupero il dettaglio sfocato...")
            val d = runCatching { Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (d != null) {
                val ok = runCatching { UpscaleNative.deblurBitmap(src, d, TILE_DEBLUR, PREPAD_DEBLUR) }.getOrDefault(false)
                if (ok) {
                    work = d
                    deb = d
                    AppLogger.log(TAG, "deblur completato")
                } else {
                    runCatching { d.recycle() }
                    // v1.2.12 (ordine di Ale): deblur morto DURANTE
                    // l'elaborazione = anche qui i file si cancellano, la
                    // prossima prova riparte dal pacchetto
                    withContext(Dispatchers.IO) { wipeDeblurModel(context) }
                    // v1.2.10: anche un deblur che muore QUI viene detto ad Ale
                    val motivo = runCatching { UpscaleNative.deblurFailReason() }.getOrDefault("").ifBlank { "elaborazione non riuscita" }
                    AppLogger.log(TAG, "deblur non riuscito: " + motivo)
                    val continua = chiediSenzaDeblur(
                        "Il deblur si è fermato durante l'elaborazione (" + motivo + ").\n\nContinuo con $restoCatena sulla foto?"
                    )
                    if (!continua) {
                        src.recycle()
                        AppLogger.log(TAG, "4K annullato da Ale dopo il fallimento del deblur")
                        onStatus("4K annullato: il deblur non è disponibile")
                        return@withContext null
                    }
                    AppLogger.log(TAG, "continuo SENZA deblur per scelta di Ale")
                }
            }
        }
        // v1.2.17 (LA SVOLTA, dopo i log dell'01/01 ore 03:29 e 03:32):
        // QUI prima c'erano pulizia GPU + RICARICA del modello 4x tra il
        // deblur e l'upscale. Era il giro che ha creato tutti i guasti
        // dal 01/01: SIGSEGV della v1.2.14 (device riciclato con la Net
        // appesa), "inferenza negata" al SECONDO tile della v1.2.15/.16
        // (rc=-1, sempre al tile 128,0, e dopo il fallimento pure il
        // loadModel rifiutava tutto). Da v1.2.16 il deblur libera DA SOLO
        // i suoi ~120 MB di pesi e i suoi allocator dedicati appena
        // finisce (nel nativo, senza toccare il device): NON serve piu'
        // smontare e rimontare niente. L'upscale usa il modello 4x
        // caricato ALL'INIZIO della catena, su un device Vulkan mai
        // toccato dal deblur: e' la topologia dell'era in cui il 4K
        // FUNZIONAVA (v1.2.5-v1.2.12), e risparmia pure i 2-3 secondi
        // del ricaricamento.
        if (deblurReady) {
            AppLogger.log(TAG, "il modello 4x resta quello caricato a inizio catena: il deblur ha gia' liberato la sua memoria da solo")
        }
        if (solo4kScelto) {
            // il deblur era stato CARICATO ma Ale ha scelto Solo 4K: si
            // liberano i suoi pesi senza toccare il device, l'upscale
            // gira con la GPU tutta per se'
            runCatching { UpscaleNative.freeDeblur() }
            AppLogger.log(TAG, "Solo 4K: pesi del deblur liberati, il device Vulkan resta caldo")
        }
        // FASE 2/3: upscale 4x
        onStatus("Upscale 4K (${src.width}x${src.height})...")
        // FIX v1.2.2: la bitmap di uscita e' 16x i pixel della sorgente: se
        // la memoria non basta, messaggio chiaro invece di un crash secco
        val up = runCatching {
            Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (up == null) {
            deb?.let { b -> runCatching { b.recycle() } }
            src.recycle()
            onStatus("Memoria insufficiente per il 4K di questa foto")
            return@withContext null
        }
        // v1.2.20 (IL FIX DECISIVO): l'upscale 4x gira NEL PROCESSO
        // ISOLATO, come il deblur. Il padre non tocca MAI Vulkan per
        // l'inferenza: il vkQueueSubmit -4 del log delle 17:31 era il
        // device del padre ammazzato dal reset del driver, e un reset non
        // si puo' impedire da software: l'unica difesa e' non avere un
        // device da ammazzare. Il risultato passa da un file temporaneo
        // (il 4x di una foto da 1 MP fa 16 MB, l'arena da 24 MB non basta).
        val outRaw = File(context.cacheDir, "sg4k_" + System.currentTimeMillis() + ".raw")
        val ok = runCatching { UpscaleNative.upscaleBitmapIsolated(work, up, TILE, PREPAD, outRaw.absolutePath) }.getOrDefault(false)
        runCatching { outRaw.delete() }
        deb?.let { b -> runCatching { b.recycle() } }
        src.recycle()
        if (!ok) {
            up.recycle()
            // v1.2.13: il motivo ESATTO che ha dato il nativo finisce
            // nel log e a schermo: niente piu' "fallita" senza motivo
            val motivoUp = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
            AppLogger.log(TAG, "upscaleBitmap fallita: $motivoUp")
            // v1.2.12 (fix del log di Capodanno): anche il modello 4x si
            // INVALIDA dopo un fallimento: prima tutto il nativo restava
            // morto in 20 ms finche' non riavviavi l'app
            UpscaleNative.invalidateModel()
            onStatus("Elaborazione 4K non riuscita: $motivoUp")
            return@withContext null
        }
        val out: Bitmap = up
        // v1.2.14 (ordine di Ale): finito l'upscale si PULISCE di nuovo:
        // il device Vulkan e le cache tornano al telefono PRIMA del
        // micro-contrasto (CPU) e del salvataggio
        onStatus("Pulizia memoria dopo l'upscale...")
        runCatching { UpscaleNative.cleanupGpu() }
        AppLogger.log(TAG, "pulizia GPU dopo l'upscale: device Vulkan e cache ncnn restituiti al telefono")
        // FASE 3/3: micro-contrasto (unsharp + saturazione) sulla foto 4K
        onStatus("Micro-contrasto finale...")
        runCatching { UpscaleNative.microcontrastBitmap(out) }
            .onFailure { AppLogger.log(TAG, "micro-contrasto non riuscito (proseguo): ${it.message}") }
        // FIX v1.2.12 (bug di Ale: "arriva al 100% ma dov'è la foto?"): il
        // salvataggio di un PNG da 25 MP richiede tempo: lo STATUS lo dice
        // CHIARO, cosi' nessuno chiude il viewer credendo che sia finita
        onStatus("Salvo la foto 4K (foto grande: richiede un po')...")
        val base = File(photoPath)
        val suffix = "_4k"
        var dest = File(base.parentFile, base.nameWithoutExtension + suffix + ".png")
        var i = 1
        while (dest.exists()) {
            dest = File(base.parentFile, base.nameWithoutExtension + suffix + "_$i.png")
            i++
        }
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                dest.outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }.isSuccess
        }
        out.recycle()
        if (saved) {
            AppLogger.log(TAG, "salvata: ${dest.absolutePath}")
            dest
        } else {
            onStatus("Salvataggio della foto 4K non riuscito")
            null
        }
    }

    private fun batteryTempC(context: Context): Float = runCatching {
        val intent = context.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        )
        val t = intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (t > 0) t / 10f else -1f
    }.getOrDefault(-1f)
}
