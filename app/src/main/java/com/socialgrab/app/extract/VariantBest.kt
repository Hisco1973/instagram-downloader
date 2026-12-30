package com.socialgrab.app.extract

import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType

/**
 * v1.2.0 (richiesta di Ale: "fai un controllo per vedere se stai prendendo
 * una foto 640 o 1080 o direttamente quella originale piu risoluzione").
 * Instagram e Threads servono ogni foto in PIU varianti (150, 320, 480,
 * 640, 1080...): il percorso principale (parseProductInfo) prende gia il
 * candidato piu largo, ma i percorsi di riserva (regex sui blocchi HTML,
 * catture della WebView che carica le anteprime della griglia) possono
 * raccattare varianti piccole o DOPPIONI della stessa foto a risoluzioni
 * diverse. Questo passaggio finale raggruppa le foto per chiave di
 * identita (l'ig_cache_key dell'URL CDN, uguale per tutte le varianti
 * della STESSA foto) e tiene SOLO la variante a risoluzione massima.
 * Nel log finisce la risoluzione scelta per ogni foto.
 */
object VariantBest {

    private fun log(msg: String) = AppLogger.log("VARIANT", msg)

    /** Marca di risoluzione nell'URL CDN: p1080x1080, s150x150, 1080x1080... */
    private fun sizeMarker(url: String): Long {
        var best = 0L
        Regex("""[p_.]?([0-9]{2,5})x([0-9]{2,5})""").findAll(url).forEach { m ->
            val w = m.groupValues[1].toLongOrNull() ?: 0L
            val h = m.groupValues[2].toLongOrNull() ?: 0L
            if (w in 100..8192 && h in 100..8192) {
                val area = w * h
                if (area > best) best = area
            }
        }
        return best
    }

    /** Chiave di identita: l'ig_cache_key (base64 dell'id media), senza il suffisso variante. */
    private fun identityKey(url: String): String? {
        val m = Regex("""ig_cache_key=([A-Za-z0-9_\-]+)""").find(url)?.groupValues?.get(1) ?: return null
        return m.substringBefore('.')
    }

    fun apply(content: ExtractedContent): ExtractedContent {
        val media = content.media
        if (media.size < 2) return content
        val migliorePerChiave = HashMap<String, MediaItem>()
        val scartati = mutableListOf<String>()
        for (item in media) {
            if (item.kind != MediaKind.PHOTO) continue
            val chiave = identityKey(item.url) ?: continue
            val precedente = migliorePerChiave[chiave]
            if (precedente == null) {
                migliorePerChiave[chiave] = item
            } else {
                val a = sizeMarker(item.url)
                val b = sizeMarker(precedente.url)
                if (a > b) {
                    scartati.add("${b}px al posto di ${a}px")
                    migliorePerChiave[chiave] = item
                } else {
                    scartati.add("${a}px, tengo ${b}px")
                }
            }
        }
        if (migliorePerChiave.isEmpty()) return content
        val risultato = media.filter { item ->
            item.kind != MediaKind.PHOTO ||
                identityKey(item.url)?.let { migliorePerChiave[it] === item } ?: true
        }
        if (scartati.isNotEmpty()) {
            log("Variant best: scarto ${scartati.size} variante/i piccole (${scartati.joinToString("; ")})")
        }
        val foto = risultato.filter { it.kind == MediaKind.PHOTO }
        val conDimensione = foto.map { sizeMarker(it.url) }.filter { it > 0 }.sortedByDescending { it }
        if (conDimensione.isNotEmpty()) {
            log("Foto tenute: ${foto.size}, aree px in ordine: ${conDimensione.joinToString(",")}")
        }
        if (risultato.size == media.size) return content
        val nuovoTipo = when {
            risultato.size > 1 -> content.contentType
            risultato.any { it.kind == MediaKind.VIDEO } -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        return content.copy(media = risultato, contentType = nuovoTipo)
    }
}
