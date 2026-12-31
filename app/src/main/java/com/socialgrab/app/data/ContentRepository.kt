package com.socialgrab.app.data

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.save.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ContentRepository(private val context: Context) {
    private val dao = AppDatabase.get(context).contentDao()

    fun observeAll(): Flow<List<ContentEntity>> = dao.observeAll()
    fun observeRecent(): Flow<List<ContentEntity>> = dao.observeRecent()

    suspend fun getById(id: Long): ContentEntity? = dao.getById(id)

    /**
     * v1.1.41 (richiesta di Ale: "se condivido o inserisco un link deve
     * controllare se l'ho gia' scaricato prima, anche se l'ho messo 3 mesi
     * prima"): cerca in TUTTA la cronologia un record con lo stesso link
     * (senza parametri) che sia stato davvero salvato con i file. Ritorna
     * il piu' recente, o null se non risulta mai scaricato.
     */
    suspend fun findAlreadyDownloaded(url: String): ContentEntity? {
        val base = url.substringBefore('?').trimEnd('/')
        if (base.isBlank()) return null
        val candidates = dao.findByUrlPrefix(base)
        return candidates.firstOrNull { c ->
            c.status == ContentStatus.SAVED_LOCALLY &&
                c.localPaths.any { p -> !p.endsWith("metadata.txt") && File(p).exists() }
        }
    }

    suspend fun createQueued(url: String, platform: Platform, type: ContentType): Long {
        val entity = ContentEntity(
            originalUrl = url,
            platform = platform,
            contentType = type,
            status = ContentStatus.QUEUED
        )
        return dao.insert(entity)
    }

    suspend fun updateExtraction(
        id: Long, status: ContentStatus, error: String?, paths: List<String>,
        thumb: String?, type: ContentType, caption: String, author: String,
        postedAt: String, likes: Long, viaExternal: Boolean
    ) = dao.updateExtraction(id, status, error, paths, thumb, type, caption, author, postedAt, likes, viaExternal)

    /** v1.1.32: registra con quale metodo e' riuscito il download (e quali sono falliti) */
    suspend fun updateMethod(id: Long, method: String, failedMethods: List<String>) =
        dao.updateMethod(id, method, failedMethods)

    /** v1.1.73: resoconto dei falliti del profilo intero + nome account recuperato */
    suspend fun updateFailedItems(id: Long, items: List<String>) = dao.updateFailedItems(id, items)

    suspend fun updateAuthor(id: Long, author: String) = dao.updateAuthor(id, author)

    /** v1.1.74 (richiesta di Ale): segna se il download ha usato il SUO account */
    suspend fun updateAccountUsed(id: Long, used: Boolean) = dao.updateAccountUsed(id, used)

    suspend fun getAllOnce(): List<ContentEntity> = dao.getAllOnce()

    suspend fun setSavedToGallery(id: Long, saved: Boolean) = dao.setSavedToGallery(id, saved)
    suspend fun setSavedToDownloads(id: Long, saved: Boolean) = dao.setSavedToDownloads(id, saved)

    /**
     * FIX v1.1.16: cancellazione a scelta di Ale.
     * - deleteFiles = true: cancella post, miniature E file originali
     * - deleteFiles = false: cancella post e miniature, i file ORIGINALI
     *   restano sul telefono (non occupano spazio in cronologia ma non
     *   si perdono)
     */
    suspend fun delete(id: Long, deleteFiles: Boolean) {
        val entity = dao.getById(id) ?: return
        withContext(Dispatchers.IO) {
            // Le miniature si cancellano sempre
            runCatching {
                File(File(context.filesDir, "thumbs"), id.toString()).deleteRecursively()
            }
            // FIX v1.1.28 (richiesta di Ale, parole sue: "quelli salvati nella
            // memoria dell'app... quelli si devono cancellare a prescindere"):
            // i file dell'archivio INTERNO dell'app (filesDir/media, i "dati
            // dell'app" di Impostazioni > Applicazioni) si cancellano SEMPRE,
            // anche quando Ale sceglie "Solo post"
            entity.localPaths.forEach { path ->
                runCatching { File(path).takeIf { it.exists() }?.delete() }
            }
            // Svuota anche la cartella del record (metadata.txt, thumbnail.jpg,
            // eventuali file rimasti): SOLO i file di questo post
            entity.localPaths.firstOrNull()?.let { first ->
                File(first).parentFile?.takeIf { it.isDirectory }?.deleteRecursively()
            }
            if (deleteFiles) {
                // FIX v1.1.27 (richiesta di Ale: "il file scaricato resta sul
                // telefono, vivo e vegeto sia in Pictures che in Download"):
                // "Post + file" cancella ANCHE le copie salvate in Galleria
                // (Immagini/SocialGrab e Video/SocialGrab, incluse le
                // sottocartelle delle categorie) e le vecchie copie in
                // Download/SocialGrab. I nomi si ricostruiscono con la STESSA
                // formula usata al salvataggio (HomeViewModel e HistoryViewModel).
                runCatching { deleteSavedCopies(entity) }
                    .onFailure { AppLogger.log("REPO", "Copie in galleria non cancellate: ${it.message}") }
            }
        }
        dao.deleteById(id)
    }

    /**
     * v1.1.68 (richiesta di Ale: "voglio unire 2 o piu' post"): unisce piu'
     * post dentro il primo selezionato. TUTTI i file degli altri post
     * vengono spostati nella cartella del primo (con le loro miniature
     * leggere rinominate) e appesi in coda ai suoi; account, link, metodo,
     * categorie e data restano quelli del PRIMO; i post di provenienza
     * vengono eliminati dal database e le loro cartelle svuotate. Le copie
     * gia' salvate in Galleria/Download dei post uniti NON si toccano.
     */
    suspend fun mergeInto(targetId: Long, sourceIds: List<Long>): Boolean {
        val target = dao.getById(targetId) ?: return false
        val sources = sourceIds.filter { it != targetId }.distinct().mapNotNull { dao.getById(it) }
        if (sources.isEmpty()) return false
        var result = false
        withContext(Dispatchers.IO) {
            val targetPaths = target.localPaths.toMutableList()
            val targetMedia = targetPaths.filter { !it.endsWith("metadata.txt") }
            val destDir: File? = targetMedia.firstOrNull()?.let { File(it).parentFile }
                ?: sources.mapNotNull { s ->
                    s.localPaths.firstOrNull { !it.endsWith("metadata.txt") }
                }.firstOrNull()?.let { File(it).parentFile }
            if (destDir != null) {
                val targetThumbs = File(File(context.filesDir, "thumbs"), targetId.toString())
                var counter = 1
                val movedPaths = mutableListOf<String>()
                for (source in sources) {
                    val sourceThumbs = File(File(context.filesDir, "thumbs"), source.id.toString())
                    for (path in source.localPaths) {
                        if (path.endsWith("metadata.txt")) continue
                        val src = File(path)
                        if (!src.exists()) continue
                        val ext = src.extension.ifBlank { "bin" }
                        var dest = File(destDir, "merge_" + counter + "." + ext)
                        counter++
                        while (dest.exists()) {
                            dest = File(destDir, "merge_" + counter + "." + ext)
                            counter++
                        }
                        val moved = runCatching {
                            if (!src.renameTo(dest)) {
                                src.copyTo(dest, overwrite = true)
                                src.delete()
                            }
                            true
                        }.getOrDefault(false)
                        if (!moved) continue
                        movedPaths.add(dest.absolutePath)
                        runCatching { targetThumbs.mkdirs() }
                        val srcThumb = File(sourceThumbs, src.nameWithoutExtension + ".jpg")
                        val dstThumb = File(targetThumbs, dest.nameWithoutExtension + ".jpg")
                        if (srcThumb.exists()) {
                            runCatching { srcThumb.renameTo(dstThumb) }
                        } else {
                            val isVideo = ext.equals("mp4", true) || ext.equals("webm", true)
                            runCatching {
                                com.socialgrab.app.util.ThumbnailGenerator.generate(dest, dstThumb, isVideo)
                            }
                        }
                    }
                    // Il post di provenienza esce dal database; la sua cartella
                    // (svuotata dei media gia' spostati) si ripulisce SOLO se e'
                    // diversa da quella di destinazione
                    runCatching { sourceThumbs.deleteRecursively() }
                    runCatching {
                        val srcDir = source.localPaths.firstOrNull()?.let { File(it).parentFile }
                        if (srcDir != null && srcDir.absolutePath != destDir.absolutePath) {
                            srcDir.deleteRecursively()
                        }
                    }
                    dao.deleteById(source.id)
                }
                if (movedPaths.isNotEmpty()) {
                    dao.update(target.copy(localPaths = targetPaths + movedPaths))
                    AppLogger.log(
                        "REPO", "Merge: " + sources.size + " post uniti nel record #" + targetId +
                            " (" + movedPaths.size + " file spostati)"
                    )
                } else {
                    AppLogger.log(
                        "REPO", "Merge nel record #" + targetId + ": nessun file da spostare, " +
                            sources.size + " post di provenienza eliminati"
                    )
                }
                result = true
            }
        }
        return result
    }

    /**
     * v1.1.36 (richiesta di Ale): cancellazione dei FILE SINGOLI selezionati
     * dentro un post (es. su 5 file ne tolgo 3). Cancella dall'archivio
     * interno dell'app (filesDir/media) i file scelti, le loro miniature
     * leggere e, se Ale lo chiede, anche le COPIE salvate in
     * Galleria/Download (i nomi si ricostruiscono con la stessa formula del
     * salvataggio). La riga del post resta, con i file rimasti.
     */
    suspend fun deleteFiles(id: Long, paths: List<String>, deleteGalleryCopies: Boolean): Boolean {
        val entity = dao.getById(id) ?: return false
        val mediaPaths = entity.localPaths.filter { !it.endsWith("metadata.txt") }
        val toDelete = paths.filter { mediaPaths.contains(it) }.distinct()
        if (toDelete.isEmpty()) return false
        withContext(Dispatchers.IO) {
            toDelete.forEach { path ->
                runCatching { File(path).takeIf { it.exists() }?.delete() }
                runCatching {
                    File(File(File(context.filesDir, "thumbs"), id.toString()),
                        File(path).nameWithoutExtension + ".jpg").delete()
                }
            }
            if (deleteGalleryCopies) {
                runCatching { deleteSavedCopiesForPaths(entity, toDelete) }
                    .onFailure { AppLogger.log("REPO", "Copie in galleria non cancellate: " + (it.message ?: "?")) }
            }
        }
        val remaining = entity.localPaths - toDelete.toSet()
        // v1.1.58 (richiesta di Ale: "quando cancello le foto deve cancellare
        // anche le thumb corrispondenti, altrimenti si vede una foto sbagliata
        // nell'anteprima"): le thumb dei file cancellati sono gia' andate,
        // ma la COVER della card restava quella del file cancellato. Ora la
        // cover si rigenera dal primo file rimasto (o si toglie se nel post
        // non resta piu' niente).
        val remainingFiles = remaining.filter { !it.endsWith("metadata.txt") && File(it).exists() }
        val thumbsDir = File(File(context.filesDir, "thumbs"), id.toString())
        var newThumb: String? = null
        if (remainingFiles.isEmpty()) {
            runCatching { File(thumbsDir, "cover.jpg").delete() }
        } else {
            val cover = File(thumbsDir, "cover.jpg")
            runCatching { cover.delete() }
            for (p in remainingFiles) {
                val f = File(p)
                val isVid = f.extension.equals("mp4", true) || f.extension.equals("webm", true)
                if (runCatching { com.socialgrab.app.util.ThumbnailGenerator.generate(f, cover, isVid) }.getOrDefault(false)) {
                    newThumb = cover.absolutePath
                    break
                }
            }
        }
        dao.update(entity.copy(localPaths = remaining, thumbnailPath = newThumb))
        AppLogger.log(
            "REPO", "Eliminati " + toDelete.size + " file dal record #" + id + " (restano " + remaining.size +
                " percorsi, cover " + (if (newThumb != null) "rigenerata" else "rimossa") + ")"
        )
        return true
    }

    /**
     * v1.1.36: come deleteSavedCopies ma SOLO per i file selezionati (i nomi
     * delle copie in Galleria/Download si ricostruiscono dagli indici).
     */
    private fun deleteSavedCopiesForPaths(entity: ContentEntity, paths: List<String>) {
        val mediaPaths = entity.localPaths.filter { !it.endsWith("metadata.txt") }
        if (mediaPaths.isEmpty()) return
        val names = mutableSetOf<String>()
        val platform = entity.platform.name.lowercase()
        val homeAuthor = entity.author.ifBlank { "autore" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val date = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date(entity.createdAt))
        paths.forEach { path ->
            val index = mediaPaths.indexOf(path)
            val suffix = if (mediaPaths.size > 1) "_" + (index + 1) else ""
            names.add(platform + "_" + homeAuthor + "_" + date + suffix + "." + File(path).extension)
        }
        val histAuthor = entity.author.ifBlank { "post" }
            .replace(Regex("[^A-Za-z0-9._-]"), "")
        paths.forEach { path ->
            names.add("SocialGrab_" + histAuthor + "_" + entity.id + "_" + File(path).name)
        }
        var removed = 0
        for (name in names) {
            val isVideo = name.endsWith(".mp4", true) || name.endsWith(".webm", true)
            removed += MediaSaver.deleteAllGalleryCopies(context, name, isVideo)
            removed += MediaSaver.deleteAllDownloadsCopies(context, name)
        }
        if (removed > 0) {
            AppLogger.log("REPO", "Copie sul telefono cancellate (" + paths.size + " file selezionati): " + removed)
        }
    }

    /**
     * FIX v1.1.27: cancella dal telefono le copie salvate in Galleria/Download
     * per questo record. I nomi dei file salvati sono deterministici, quindi
     * si ricostruiscono dall'entity (funziona anche per i salvataggi fatti
     * con le versioni precedenti, senza nuove colonne nel database).
     */
    private fun deleteSavedCopies(entity: ContentEntity) {
        val mediaPaths = entity.localPaths.filter { !it.endsWith("metadata.txt") }
        if (mediaPaths.isEmpty()) return
        val names = mutableSetOf<String>()
        // 1) Nomi usati da HomeViewModel.performSave / saveSingleFile:
        //    {piattaforma}_{autore}_{yyyyMMdd_HHmmss}(_N).{est}
        val platform = entity.platform.name.lowercase()
        val homeAuthor = entity.author.ifBlank { "autore" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val date = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date(entity.createdAt))
        mediaPaths.forEachIndexed { index, path ->
            val file = File(path)
            val suffix = if (entity.localPaths.size > 1) "_${index + 1}" else ""
            names.add("${platform}_${homeAuthor}_${date}${suffix}.${file.extension}")
        }
        // 2) Nomi usati da HistoryViewModel.saveToGallery:
        //    SocialGrab_{autore}_{id}_{nomefile}
        val histAuthor = entity.author.ifBlank { "post" }
            .replace(Regex("[^A-Za-z0-9._-]"), "")
        mediaPaths.forEach { path ->
            names.add("SocialGrab_${histAuthor}_${entity.id}_${File(path).name}")
        }
        // 3) Il file metadata_*.txt salvato in Download/SocialGrab
        names.add("metadata_${platform}_${entity.author.ifBlank { "autore" }}.txt")
        var removed = 0
        for (name in names) {
            val isVideo = name.endsWith(".mp4", true) || name.endsWith(".webm", true)
            removed += MediaSaver.deleteAllGalleryCopies(context, name, isVideo)
            removed += MediaSaver.deleteAllDownloadsCopies(context, name)
        }
        if (removed > 0) {
            AppLogger.log("REPO", "Copie sul telefono cancellate per il record #${entity.id}: $removed file")
        }
    }

    // ---------- v1.1.18: categorie/tag ----------

    fun observeCategories(): Flow<List<CategoryEntity>> = dao.observeCategories()

    /** Crea una categoria (ignorata se esiste gia'). */
    suspend fun createCategory(name: String) {
        val clean = name.trim()
        if (clean.isNotEmpty()) dao.insertCategory(CategoryEntity(clean))
    }

    /**
     * Assegna le categorie a un contenuto (tag multipli) e registra le
     * categorie nuove nella tabella, cosi' restano anche se il contenuto
     * viene cancellato.
     */
    suspend fun setCategories(id: Long, categories: List<String>) {
        val clean = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        dao.updateCategories(id, clean)
        clean.forEach { dao.insertCategory(CategoryEntity(it)) }
    }

    /**
     * v1.1.50 (richiesta di Ale): aggiunge UNA categoria a un contenuto
     * senza toccare quelle che ha gia' (merge, non replace). Usato dai chip
     * nei riquadri della Home e dal pulsante della selezione multipla.
     */
    suspend fun addToCategory(id: Long, category: String) {
        val clean = category.trim()
        if (clean.isEmpty()) return
        val c = dao.getById(id) ?: return
        if (!c.categories.contains(clean)) setCategories(id, c.categories + clean)
    }

    /** Cancella la categoria ovunque (tabella E tag sui contenuti). */
    suspend fun deleteCategoryEverywhere(name: String) {
        dao.deleteCategory(name)
        val all = dao.getAllOnce()
        all.forEach { content ->
            if (content.categories.contains(name)) {
                dao.updateCategories(content.id, content.categories - name)
            }
        }
    }

    /**
     * v1.2.6: aggiunge la foto 4K appena prodotta dal Rendi 4K al record
     * del post (cosi' la ritrovi tra le foto del post, anche dopo il
     * riavvio dell'app). Torna il record aggiornato, o null se il post
     * non esiste piu'.
     */
    suspend fun addMediaPath(id: Long, path: String): ContentEntity? {
        val c = dao.getById(id) ?: return null
        if (path in c.localPaths) return c
        val paths = c.localPaths + path
        dao.updateLocalPaths(id, paths)
        AppLogger.log("REPO", "Foto 4K aggiunta al record #$id (${paths.size} file)")
        return dao.getById(id)
    }

    /**
     * v1.2.12 (richiesta di Ale): la foto 4K entra nel record SUBITO DOPO
     * l'originale, non in coda: se l'originale e' la prima foto del post,
     * la 4K e' la seconda.
     */
    suspend fun addMediaPathAfter(id: Long, afterPath: String, path: String): ContentEntity? {
        val c = dao.getById(id) ?: return null
        if (path in c.localPaths) return c
        val paths = c.localPaths.toMutableList()
        val idx = paths.indexOf(afterPath)
        if (idx >= 0) paths.add(idx + 1, path) else paths.add(path)
        dao.updateLocalPaths(id, paths)
        AppLogger.log("REPO", "Foto 4K aggiunta al record #$id dopo l'originale (${paths.size} file)")
        return dao.getById(id)
    }

    suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            File(context.filesDir, "media").deleteRecursively()
            File(context.filesDir, "thumbs").deleteRecursively()
        }
        dao.clearAll()
    }
}
