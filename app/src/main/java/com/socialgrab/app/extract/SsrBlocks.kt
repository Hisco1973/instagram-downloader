package com.socialgrab.app.extract

import org.json.JSONObject

/**
 * v1.1.50 (dal log v1.1.49 di Ale: il trucco Googlebot su Threads e'
 * MORTO, la pagina crawler arriva ma con ZERO media dentro; il metodo
 * nuovo viene da go-threads, github.com/anatolykoptev/go-threads,
 * progetto attivo al 12/11/2026 con i test sulle pagine vere): Threads
 * PRECARICA i dati del post dentro l'HTML della pagina come blocchi
 *
 *   "result":{"data":{...}},"sequence_number":N
 *
 * (forma attuale da settembre 2026: il post sta in {"media":<post>};
 * forma legacy: {"mediaData":{"edges":[{"node":{"thread_items":
 * [{"post":...}]}}]}}). I blocchi si estraggono a CONTEGGIO DI GRAFFE
 * (niente regex fragili sul JSON annidato) e si provano 3 varianti di
 * escaping: raw, HTML-escaped (&quot;) e JS-escaped (\"): ogni pagina li
 * nasconde in modo diverso. La WebView e' un browser VERO con TLS VERO:
 * se i blocchi esistono da qualche parte senza login, e' nella SUA pagina.
 */
object SsrBlocks {

    private const val PREFIX = "\"result\":{\"data\":"

    /**
     * Cerca il post (pinnato sul suo shortcode) nei blocchi SSR dell'HTML.
     * Ritorna il nodo JSON del post o null. Logga i conteggi per riga: il
     * prossimo log di Ale dice se i blocchi ci sono o no, a colpo sicuro.
     */
    fun findPost(html: String, code: String?, log: (String) -> Unit): JSONObject? {
        val variants = listOf(
            "raw" to html,
            "html-unescape" to htmlUnescaped(html),
            "js-unescape" to html.replace("\\\"", "\"")
        )
        for ((name, raw) in variants) {
            val blocks = scan(raw)
            log("Blocchi SSR result ($name): ${blocks.size} su ${raw.length} byte")
            for (b in blocks) {
                // forma attuale (2026-09): {"media":<post>}
                val media = b.optJSONObject("media")
                if (media != null && media.optString("code").isNotBlank()) {
                    if (code == null || media.optString("code") == code) return media
                }
                // forma legacy: mediaData.edges[].node.thread_items[].post
                val edges = b.optJSONObject("mediaData")?.optJSONArray("edges")
                if (edges != null) {
                    for (e in 0 until edges.length()) {
                        val items = edges.optJSONObject(e)?.optJSONObject("node")
                            ?.optJSONArray("thread_items") ?: continue
                        for (t in 0 until items.length()) {
                            val post = items.optJSONObject(t)?.optJSONObject("post") ?: continue
                            if (post.optString("code").isNotBlank() &&
                                (code == null || post.optString("code") == code)
                            ) {
                                return post
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun scan(raw: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var from = 0
        while (true) {
            val idx = raw.indexOf(PREFIX, from)
            if (idx < 0) break
            val start = idx + PREFIX.length
            val objStr = braceObject(raw, start)
            if (objStr != null) {
                runCatching { out.add(JSONObject(objStr)) }
            }
            from = start
        }
        return out
    }

    /** Oggetto JSON che inizia a [start]: conteggio delle graffe saltando le stringhe. */
    private fun braceObject(s: String, start: Int): String? {
        if (start >= s.length || s[start] != '{') return null
        var depth = 0
        var i = start
        while (i < s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return s.substring(start, i + 1)
                }
                '"' -> {
                    i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\') i++
                        i++
                    }
                }
            }
            i++
        }
        return null
    }

    /** Media di un post SSR: carosello se c'e', altrimenti il nodo stesso. */
    fun mediaFromPost(post: JSONObject, out: MutableList<MediaItem>) {
        val carousel = post.optJSONArray("carousel_media")
        if (carousel != null && carousel.length() > 0) {
            for (i in 0 until carousel.length()) {
                carousel.optJSONObject(i)?.let { mediaFromNode(it, out) }
            }
            return
        }
        mediaFromNode(post, out)
    }

    /** Il primo video progressivo valido + la foto piu' larga (minimo 200px). */
    private fun mediaFromNode(node: JSONObject, out: MutableList<MediaItem>) {
        node.optJSONArray("video_versions")?.let { versions ->
            for (i in 0 until versions.length()) {
                val v = versions.optJSONObject(i) ?: continue
                val u = JsonUtil.unescape(v.optString("url"))
                if (u.startsWith("http")) {
                    out.add(MediaItem(u, MediaKind.VIDEO))
                    break
                }
            }
        }
        node.optJSONObject("image_versions2")?.optJSONArray("candidates")?.let { cands ->
            var bestW = 0
            var bestU: String? = null
            for (i in 0 until cands.length()) {
                val c = cands.optJSONObject(i) ?: continue
                val w = c.optInt("width", 0)
                val u = JsonUtil.unescape(c.optString("url"))
                if (u.startsWith("http") && w > bestW) {
                    bestW = w
                    bestU = u
                }
            }
            if (bestU != null && bestW >= 200) out.add(MediaItem(bestU, MediaKind.PHOTO))
        }
    }

    /** Unescape delle entita' HTML (&amp; per ultimo). */
    private fun htmlUnescaped(html: String): String {
        var out = html
        out = out.replace("&quot;", "\"").replace("&#34;", "\"").replace("&#x22;", "\"")
        out = out.replace("&apos;", "\"").replace("&#39;", "\"").replace("&#x27;", "\"")
        out = out.replace("&lt;", "<").replace("&gt;", ">")
        return out.replace("&amp;", "&")
    }
}
