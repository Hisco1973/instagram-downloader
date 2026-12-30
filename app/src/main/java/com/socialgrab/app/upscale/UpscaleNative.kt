package com.socialgrab.app.upscale

import android.graphics.Bitmap

/**
 * v1.2.0: bridge verso il motore nativo ncnn (libreria sg_upscale, Vulkan).
 * Se la libreria nativa non carica, [available] risponde false e l'app va
 * avanti senza il pulsante 4K invece di crashare.
 */
object UpscaleNative {
    private var loaded = false

    val available: Boolean
        get() = runCatching { load(); vulkanOk() }.getOrDefault(false)

    @Synchronized
    private fun load() {
        if (!loaded) {
            System.loadLibrary("sg_upscale")
            loaded = true
        }
    }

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

    /** Avanzamento 0..1 dell'upscale in corso. */
    external fun progress(): Float
}
