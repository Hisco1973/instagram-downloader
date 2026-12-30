package com.socialgrab.app.upscale

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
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
 */
object UpscaleEngine {
    private const val TAG = "RENDI4K"
    private const val PARAM_FILE = "ultrasharp-4x.param"
    private const val BIN_FILE = "ultrasharp-4x.bin"
    private const val TILE = 128
    private const val PREPAD = 10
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

    /** Avanzamento 0..1 dell'upscale in corso (letto dal nativo). */
    fun progress(): Float = runCatching { UpscaleNative.progress() }.getOrDefault(0f)

    /**
     * v1.2.1 (richiesta di Ale): il modello e' gia' DENTRO l'APK (assets
     * models/4k): la prima volta lo copia nella memoria interna dell'app
     * (33 MB, un secondo), ZERO download da internet. Torna il file .param
     * pronto per ncnn; null se non e' riuscito.
     */
    fun ensureModel(context: Context): File? {
        val dir = File(context.filesDir, "models/4k")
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
            if (param.exists() && bin.exists()) param else null
        } catch (e: Exception) {
            AppLogger.log(TAG, "ensureModel errore: ${e.message}")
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
     * RENDI 4K di una foto: upscale 4x on-device e salvataggio accanto
     * all'originale (nome_4k.png). Torna il file creato o null.
     */
    suspend fun rendi4k(
        context: Context,
        photoPath: String,
        onStatus: (String) -> Unit = {}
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
        onStatus("Preparo il modello 4K...")
        val param = withContext(Dispatchers.IO) { ensureModel(context) }
        if (param == null) {
            onStatus("Modello 4K non pronto (vedi log)")
            return@withContext null
        }
        val bin = File(param.parentFile, BIN_FILE)
        if (!runCatching { UpscaleNative.loadModel(param.absolutePath, bin.absolutePath) }.getOrDefault(false)) {
            onStatus("Modello 4K non caricato (vedi log)")
            return@withContext null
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
        AppLogger.log(TAG, "rendi4k: ${src.width}x${src.height} -> ${src.width * 4}x${src.height * 4}")
        onStatus("Elaboro in 4K (${src.width}x${src.height})...")
        // FIX v1.2.2: la bitmap di uscita e' 16x i pixel della sorgente: se
        // la memoria non basta, messaggio chiaro invece di un crash secco
        val out = runCatching {
            Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (out == null) {
            src.recycle()
            onStatus("Memoria insufficiente per il 4K di questa foto")
            return@withContext null
        }
        val ok = runCatching { UpscaleNative.upscaleBitmap(src, out, TILE, PREPAD) }.getOrDefault(false)
        src.recycle()
        if (!ok) {
            out.recycle()
            AppLogger.log(TAG, "upscaleBitmap fallita")
            onStatus("Elaborazione 4K non riuscita (vedi log)")
            return@withContext null
        }
        onStatus("Salvo la foto 4K...")
        val base = File(photoPath)
        var dest = File(base.parentFile, base.nameWithoutExtension + "_4k.png")
        var i = 1
        while (dest.exists()) {
            dest = File(base.parentFile, base.nameWithoutExtension + "_4k_$i.png")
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
