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
    // v1.2.24 (richiesta di Ale): CHOOSER dei modelli di nitidezza al
    // Rendi 4K. Ogni modello vive negli assets in una sua cartella
    // models/<key>; i 4 nuovi (Fatality, DF2K-JPEG, Nomos8kSC, RealSR-v3)
    // arrivano GIÁ in formato ncnn da tumuyan2/realsr-models (li scarica
    // la CI con cache: niente conversioni). I 4x fanno TUTTO loro il 4x
    // in una passata sola (UltraSharp saltato, scelta di Ale); gli 1x
    // nitidezzano e poi il 4x tocca a UltraSharp, SOLO se Ale dice
    // continua davanti al risultato del primo passaggio.
    enum class SharpModel(
        val key: String,
        val label: String,
        val sub: String,
        val scale4x: Boolean,
        val paramFile: String,
        val binFile: String,
        val tile: Int,
        val prepad: Int
    ) {
        NAFNET("deblur", "Deblur classico (NAFNet)", "1x: recupera lo sfocato, poi upscale 4x", false, "deblur.param", "deblur.bin", 256, 64),
        FATALITY("fatality", "Nitidezza + denoise (Fatality)", "1x: sharpen & denoise, poi upscale 4x", false, "fatality.param", "fatality.bin", 256, 16),
        DF2K_JPEG("df2kjpeg", "Anti-JPEG (DF2K)", "4x diretto: ripulisce la compressione, niente UltraSharp", true, "df2kjpeg.param", "df2kjpeg.bin", 128, 10),
        NOMOS("nomos", "Foto realistica (Nomos8kSC)", "4x diretto: foto e pelli naturali, niente UltraSharp", true, "nomos.param", "nomos.bin", 128, 10),
        REALV3("realv3", "Bilanciato (RealSR v3)", "4x diretto: generale e veloce, niente UltraSharp", true, "realv3.param", "realv3.bin", 128, 10)
    }

    /** v1.2.24: la decisione di Ale davanti al risultato del primo passaggio. */
    enum class MidDecision { CONTINUA, SALVA, ANNULLA }
    // v1.2.12: timbro dei modelli copiati: dentro la cartella di ogni modello
    // c'e' copied_for.txt col versionCode che l'ha copiato. Se non e' quello
    // di ADESSO la cartella si cancella e si ricopia (vedi refreshIfStale)
    private const val STAMP_FILE = "copied_for.txt"
    // v1.2.24: tile e prepad del primo passaggio stanno nell'enum
    // SharpModel (NAFNet vuole 256+64=384 per il suo TLSC, Fatality 1x
    // ESRGAN gira bene a 256+16, i 4x usano 128+10 come UltraSharp)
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
     * v1.2.24: copia dal pacchetto il modello di nitidezza SCELTO da Ale
     * nel chooser (assets models/<key>). Stessa blindatura di sempre:
     * timbro copied_for.txt col versionCode (mai riusare file copiati da
     * una versione vecchia) e copia atomica (.part + rename). Torna il
     * file .param pronto per ncnn; null se il modello non e' nel pacchetto
     * (in quel caso la catena lo dice e decide Ale, come sempre).
     */
    fun ensureSharpModel(context: Context, modello: SharpModel): File? {
        val dir = File(context.filesDir, "models/" + modello.key)
        refreshIfStale(dir)
        if (!dir.exists()) dir.mkdirs()
        val param = File(dir, modello.paramFile)
        val bin = File(dir, modello.binFile)
        return try {
            if (!param.exists() || param.length() < 500L) {
                copyAsset(context, "models/" + modello.key + "/" + modello.paramFile, param)
            }
            if (!bin.exists() || bin.length() < 100_000L) {
                copyAsset(context, "models/" + modello.key + "/" + modello.binFile, bin)
            }
            if (param.exists() && bin.exists()) {
                File(dir, STAMP_FILE).writeText(BuildConfig.VERSION_CODE.toString())
                param
            } else {
                null
            }
        } catch (e: Exception) {
            AppLogger.log(TAG, "modello " + modello.key + " non presente nel pacchetto: " + e.message)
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
     * v1.2.12 (ordine di Ale, URLATO): a OGNI crash o fallimento della
     * nitidezza i file del modello si CANCELLANO: alla prossima prova si
     * ricaricano dal pacchetto. Mai ripresentare a ncnn un file che
     * l'ha fatta crashare. v1.2.24: vale per OGNI modello del chooser.
     */
    private fun wipeSharpModel(context: Context, key: String) {
        val dir = File(context.filesDir, "models/" + key)
        if (dir.exists()) {
            dir.deleteRecursively()
            AppLogger.log(TAG, "nitidezza " + key + " fallita: cancello i file del modello, la prossima prova lo ricopia dal pacchetto")
        }
        // v1.2.12 (fix del log di Capodanno): si butta ANCHE lo stato in
        // memoria del nativo: prima i file si cancellavano ma g_debLoaded
        // restava true e il "pronto" della volta dopo era una bugia
        UpscaleNative.invalidateDeblur()
    }

    /**
     * RENDI 4K di una foto, v1.2.24 CATENA COL CHOOSER: Ale sceglie il
     * modello di nitidezza, il primo passaggio gira e si FERMA: il
     * risultato VERO (bitmap a piena risoluzione, non una preview
     * decodata) finisce nel confronto del viewer, e davanti a quello Ale
     * decide: continuare col 4x, salvare la foto fino a quel punto o
     * annullare. I modelli 4x del chooser (DF2K-JPEG, Nomos8kSC,
     * RealSR-v3) fanno TUTTO loro il 4x in una passata sola: UltraSharp
     * saltato, la decisione e' solo salvare o annullare. Torna il file
     * creato o null.
     */
    suspend fun rendi4k(
        context: Context,
        photoPath: String,
        modello: SharpModel,
        onStatus: (String) -> Unit = {},
        // v1.2.10 (richiesta di Ale, urlata a ragione): se la nitidezza
        // e' morta NON si va avanti in silenzio: l'app chiede e decide
        // Ale. false = annulla tutto il 4K
        chiediSenzaDeblur: suspend (String) -> Boolean = { false },
        // v1.2.24 (richiesta di Ale, URLATA: "il risultato che vedo deve
        // essere quello REALE non una roba grezza"): lo STOP dopo il
        // primo passaggio. La bitmap e' quella VERA a piena risoluzione:
        // la guarda nel confronto del viewer e risponde CONTINUA / SALVA
        // / ANNULLA. La bitmap resta dell'engine: il viewer NON la ricicla.
        mostraIntermedio: suspend (bitmap: Bitmap, is4x: Boolean) -> MidDecision
    ): File? {
        // v1.2.14 (ordine di Ale): OGNI uscita dal 4K, buona o cattiva,
        // restituisce TUTTA la memoria GPU al telefono
        val result = withContext(Dispatchers.Default) {
            rendi4kBody(context, photoPath, modello, onStatus, chiediSenzaDeblur, mostraIntermedio)
        }
        runCatching { UpscaleNative.cleanupGpu() }
        AppLogger.log(TAG, "pulizia GPU di fine 4K (riuscito=" + (result != null) + "): memoria restituita al telefono")
        return result
    }

    private suspend fun rendi4kBody(
        context: Context,
        photoPath: String,
        modello: SharpModel,
        onStatus: (String) -> Unit,
        chiediSenzaDeblur: suspend (String) -> Boolean,
        mostraIntermedio: suspend (bitmap: Bitmap, is4x: Boolean) -> MidDecision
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
        // v1.2.14 (ordine di Ale): su una _4k non si rifà NIENTE
        if (File(photoPath).nameWithoutExtension.contains("_4k")) {
            AppLogger.log(TAG, "foto gia' 4K: niente da rifare (ripasso tolto, ordine di Ale)")
            onStatus("Questa foto e' gia' 4K")
            return@withContext null
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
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
        AppLogger.log(TAG, "rendi4k [" + modello.key + "]: ${src.width}x${src.height} (passa unica 4x=" + modello.scale4x + ")")
        // ===== FASE 1: il modello di nitidezza SCELTO da Ale =====
        var intermedio: Bitmap? = null
        var saltaStop = false
        if (modello.scale4x) {
            // PASSA UNICA (scelta di Ale): il modello scelto fa lui il 4x,
            // UltraSharp dopo e' SALTAto
            onStatus("Preparo ${modello.label}...")
            val mparam = withContext(Dispatchers.IO) { ensureSharpModel(context, modello) }
            if (mparam == null) {
                src.recycle()
                onStatus("Modello non pronto (vedi log)")
                return@withContext null
            }
            val mbin = File(mparam.parentFile, modello.binFile)
            if (!runCatching { UpscaleNative.loadModel(mparam.absolutePath, mbin.absolutePath) }.getOrDefault(false)) {
                val motivoLoad = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
                AppLogger.log(TAG, "modello " + modello.key + " non pronto: $motivoLoad")
                src.recycle()
                onStatus("Motore non pronto: $motivoLoad")
                return@withContext null
            }
            onStatus("${modello.label}: 4x (${src.width}x${src.height})...")
            val up = runCatching {
                Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            if (up == null) {
                src.recycle()
                onStatus("Memoria insufficiente per il 4K di questa foto")
                return@withContext null
            }
            val outRaw = File(context.cacheDir, "sg4k_" + System.currentTimeMillis() + ".raw")
            val ok = runCatching { UpscaleNative.upscaleBitmapIsolated(src, up, modello.tile, modello.prepad, outRaw.absolutePath) }.getOrDefault(false)
            runCatching { outRaw.delete() }
            if (!ok) {
                up.recycle()
                src.recycle()
                val motivoUp = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
                AppLogger.log(TAG, "upscaleBitmap fallita: $motivoUp")
                UpscaleNative.invalidateModel()
                onStatus("Elaborazione non riuscita: $motivoUp")
                return@withContext null
            }
            src.recycle()
            intermedio = up
        } else {
            // 1x: la nitidezza gira a dimensione piena; il 4x viene dopo,
            // SOLO se Ale lo chiede davanti al risultato
            onStatus("Preparo ${modello.label}...")
            var ready = false
            val dparam = withContext(Dispatchers.IO) { ensureSharpModel(context, modello) }
            if (dparam != null) {
                val dbin = File(dparam.parentFile, modello.binFile)
                ready = runCatching { UpscaleNative.loadDeblur(dparam.absolutePath, dbin.absolutePath) }.getOrDefault(false)
            }
            if (!ready) {
                withContext(Dispatchers.IO) { wipeSharpModel(context, modello.key) }
                val motivo = if (dparam != null) {
                    runCatching { UpscaleNative.deblurFailReason() }.getOrDefault("caricamento non riuscito")
                } else {
                    "modello non presente nel pacchetto"
                }
                AppLogger.log(TAG, "nitidezza " + modello.key + " NON disponibile: " + motivo)
                val continua = chiediSenzaDeblur(
                    "La nitidezza ${modello.label} non funziona ($motivo).\n\nContinuo lo stesso con l'upscale 4x?"
                )
                if (!continua) {
                    src.recycle()
                    AppLogger.log(TAG, "4K annullato da Ale: la nitidezza non c'e'")
                    onStatus("4K annullato: la nitidezza non è disponibile")
                    return@withContext null
                }
                AppLogger.log(TAG, "Ale ha deciso: continuo SENZA nitidezza (solo upscale 4x)")
                saltaStop = true
            } else {
                onStatus("${modello.label}: ${src.width}x${src.height}...")
                val d = runCatching { Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888) }.getOrNull()
                if (d == null) {
                    // niente bitmap per la nitidezza: si va diretti al 4x
                    saltaStop = true
                } else {
                    val ok = runCatching { UpscaleNative.deblurBitmap(src, d, modello.tile, modello.prepad) }.getOrDefault(false)
                    if (ok) {
                        intermedio = d
                        AppLogger.log(TAG, "nitidezza " + modello.key + " completata")
                    } else {
                        runCatching { d.recycle() }
                        withContext(Dispatchers.IO) { wipeSharpModel(context, modello.key) }
                        val motivo = runCatching { UpscaleNative.deblurFailReason() }.getOrDefault("").ifBlank { "elaborazione non riuscita" }
                        AppLogger.log(TAG, "nitidezza " + modello.key + " non riuscita: " + motivo)
                        val continua = chiediSenzaDeblur(
                            "La nitidezza si è fermata durante l'elaborazione ($motivo).\n\nContinuo con l'upscale 4x sulla foto?"
                        )
                        if (!continua) {
                            src.recycle()
                            AppLogger.log(TAG, "4K annullato da Ale dopo il fallimento della nitidezza")
                            onStatus("4K annullato: la nitidezza non è disponibile")
                            return@withContext null
                        }
                        saltaStop = true
                    }
                }
            }
        }
        // ===== STOP (richiesta di Ale, URLATA): il risultato VERO del
        // primo passaggio, a PIENA risoluzione nel confronto del viewer.
        // La decisione e' SOLO sua: continuare col 4x, salvare la foto
        // fino a qui o annullare tutto
        var work: Bitmap
        if (intermedio != null && !saltaStop) {
            val res = intermedio
            val dec = mostraIntermedio(res, modello.scale4x)
            if (dec == MidDecision.ANNULLA) {
                AppLogger.log(TAG, "Ale ha annullato davanti al risultato del primo passaggio")
                res.recycle()
                if (!modello.scale4x) src.recycle()
                onStatus("4K annullato")
                return@withContext null
            } else if (dec == MidDecision.SALVA || modello.scale4x) {
                // SALVA, oppure CONTINUA su un 4x gia' fatto (il viewer non
                // offre il bottone in quel caso, ma se arriva vale come salva)
                onStatus("Salvo la foto (foto grande: richiede un po')...")
                val dest = salvaBitmap(photoPath, res, if (modello.scale4x) "_4k" else "_nitida")
                res.recycle()
                if (!modello.scale4x) src.recycle()
                if (dest != null) {
                    AppLogger.log(TAG, "salvata al primo passaggio: ${dest.absolutePath}")
                    return@withContext dest
                }
                onStatus("Salvataggio non riuscito")
                return@withContext null
            } else {
                // CONTINUA: il risultato 1x diventa l'input dell'upscale
                work = res
                src.recycle()
                AppLogger.log(TAG, "Ale ha detto continua: il risultato 1x va in upscale 4x")
            }
        } else {
            work = src
        }
        // ===== FASE 2: upscale 4x UltraSharp (solo per i modelli 1x) =====
        onStatus("Preparo UltraSharp 4x...")
        val uparam = withContext(Dispatchers.IO) { ensureModel(context) }
        if (uparam == null) {
            work.recycle()
            onStatus("Modello 4K non pronto (vedi log)")
            return@withContext null
        }
        val ubin = File(uparam.parentFile, BIN_FILE)
        if (!runCatching { UpscaleNative.loadModel(uparam.absolutePath, ubin.absolutePath) }.getOrDefault(false)) {
            val motivoLoad = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
            AppLogger.log(TAG, "motore 4K non pronto: $motivoLoad")
            work.recycle()
            onStatus("Motore 4K non pronto: $motivoLoad")
            return@withContext null
        }
        onStatus("Upscale 4K (${work.width}x${work.height})...")
        val up = runCatching {
            Bitmap.createBitmap(work.width * 4, work.height * 4, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (up == null) {
            work.recycle()
            onStatus("Memoria insufficiente per il 4K di questa foto")
            return@withContext null
        }
        val outRaw = File(context.cacheDir, "sg4k_" + System.currentTimeMillis() + ".raw")
        val ok = runCatching { UpscaleNative.upscaleBitmapIsolated(work, up, TILE, PREPAD, outRaw.absolutePath) }.getOrDefault(false)
        runCatching { outRaw.delete() }
        work.recycle()
        if (!ok) {
            up.recycle()
            val motivoUp = runCatching { UpscaleNative.upscaleFailReason() }.getOrDefault("motivo sconosciuto")
            AppLogger.log(TAG, "upscaleBitmap fallita: $motivoUp")
            UpscaleNative.invalidateModel()
            onStatus("Elaborazione 4K non riuscita: $motivoUp")
            return@withContext null
        }
        val out: Bitmap = up
        // v1.2.14 (ordine di Ale): finito l'upscale si PULISCE di nuovo
        onStatus("Pulizia memoria dopo l'upscale...")
        runCatching { UpscaleNative.cleanupGpu() }
        AppLogger.log(TAG, "pulizia GPU dopo l'upscale: device Vulkan e cache ncnn restituiti al telefono")
        // FASE 3: micro-contrasto (unsharp + saturazione) sulla foto 4K
        onStatus("Micro-contrasto finale...")
        runCatching { UpscaleNative.microcontrastBitmap(out) }
            .onFailure { AppLogger.log(TAG, "micro-contrasto non riuscito (proseguo): ${it.message}") }
        onStatus("Salvo la foto 4K (foto grande: richiede un po')...")
        val dest = salvaBitmap(photoPath, out, "_4k")
        out.recycle()
        if (dest != null) {
            AppLogger.log(TAG, "salvata: ${dest.absolutePath}")
            dest
        } else {
            onStatus("Salvataggio della foto 4K non riuscito")
            null
        }
    }

    /**
     * v1.2.24: salvataggio PNG accanto all'originale (nome + suffisso,
     * con contatore se esiste gia'). Torna il file creato o null.
     */
    private suspend fun salvaBitmap(photoPath: String, bmp: Bitmap, suffix: String): File? {
        val base = File(photoPath)
        var dest = File(base.parentFile, base.nameWithoutExtension + suffix + ".png")
        var i = 1
        while (dest.exists()) {
            dest = File(base.parentFile, base.nameWithoutExtension + suffix + "_" + i + ".png")
            i++
        }
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                dest.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }.isSuccess
        }
        return if (saved) dest else null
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
