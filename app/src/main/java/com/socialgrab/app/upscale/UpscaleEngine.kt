package com.socialgrab.app.upscale

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.socialgrab.app.core.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * v1.2.0 (richiesta di Ale): motore "Rendi 4K".
 * Upscale 4x ON-DEVICE con la rete 4x-UltraSharp (la stessa "Nitidezza" di
 * Upscayl, NON quantizzata) via ncnn + Vulkan. Il modello si scarica da
 * internet solo al primo uso (33 MB), poi resta in filesDir e funziona
 * offline. La foto nitida viene salvata ACCANTO all'originale come
 * nome_4k.png.
 */
object UpscaleEngine {
    private const val TAG = "RENDI4K"
    private const val MODEL_BASE =
        "https://raw.githubusercontent.com/upscayl/upscayl/main/resources/models/"
    private const val PARAM_FILE = "ultrasharp-4x.param"
    private const val BIN_FILE = "ultrasharp-4x.bin"
    private const val TILE = 128
    private const val PREPAD = 10
    private const val MAX_MP = 12_000_000L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
    }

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
    fun compat(context: Context): CompatReport {
        val arm64 = Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mem)
        val ramGb = if (mem.totalMem > 0) mem.totalMem / 1024f / 1024f / 1024f else 0f
        val vulkanFeature = runCatching {
            context.packageManager.hasSystemFeature("android.hardware.vulkan.version") ||
                context.packageManager.hasSystemFeature("android.hardware.vulkan.compute")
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
        AppLogger.log(TAG, "compat: model=$model soc=$soc ram=${"%.1f".format(ramGb)}GB vulkan=$vulkan arm64=$arm64 ok=${reasons.isEmpty()}")
        return CompatReport(reasons.isEmpty(), model, soc, ramGb, vulkan, arm64, reasons)
    }

    /** Avanzamento 0..1 dell'upscale in corso (letto dal nativo). */
    fun progress(): Float = runCatching { UpscaleNative.progress() }.getOrDefault(0f)

    /**
     * Scarica il modello 4x-UltraSharp se manca (una volta sola) e torna il
     * file .param; null se non e' riuscito.
     */
    fun ensureModel(context: Context): File? {
        val dir = File(context.filesDir, "models/4k")
        if (!dir.exists()) dir.mkdirs()
        val param = File(dir, PARAM_FILE)
        val bin = File(dir, BIN_FILE)
        return try {
            if (!param.exists() || param.length() < 100_000L) {
                download(MODEL_BASE + PARAM_FILE, param)
            }
            if (!bin.exists() || bin.length() < 1_000_000L) {
                download(MODEL_BASE + BIN_FILE, bin)
            }
            if (param.exists() && bin.exists()) param else null
        } catch (e: Exception) {
            AppLogger.log(TAG, "ensureModel errore: ${e.message}")
            null
        }
    }

    private fun download(url: String, dest: File) {
        AppLogger.log(TAG, "scarico modello: $url")
        dest.parentFile?.mkdirs()
        val tmp = File(dest.absolutePath + ".part")
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val input = resp.body?.byteStream() ?: throw IllegalStateException("body vuoto")
            tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (tmp.length() < 1000L) throw IllegalStateException("file troppo piccolo")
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
            onStatus("Modello 4K non scaricato (serve internet la prima volta)")
            return@withContext null
        }
        val bin = File(param.parentFile, BIN_FILE)
        if (!runCatching { UpscaleNative.loadModel(param.absolutePath, bin.absolutePath) }.getOrDefault(false)) {
            onStatus("Modello 4K non caricato (vedi log)")
            return@withContext null
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val src = BitmapFactory.decodeFile(photoPath, opts)
        if (src == null) {
            onStatus("Non riesco a leggere la foto")
            return@withContext null
        }
        val mp = src.width.toLong() * src.height.toLong()
        if (mp > MAX_MP) {
            src.recycle()
            onStatus("Foto troppo grande per il 4K (${mp / 1_000_000} MP, max 12)")
            return@withContext null
        }
        AppLogger.log(TAG, "rendi4k: ${src.width}x${src.height} -> ${src.width * 4}x${src.height * 4}")
        onStatus("Elaboro in 4K (${src.width}x${src.height})...")
        val out = Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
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
