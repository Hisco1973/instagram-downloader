package com.socialgrab.app.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.Platform
import com.socialgrab.app.save.MediaSaver
import com.socialgrab.app.work.DownloadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HistoryFilters(
    val query: String = "",
    val platform: Platform? = null,
    val typeFilter: String? = null,
    /** v1.1.18: null = nessun filtro categoria; "" = "senza categoria" */
    val category: String? = null,
    /** v1.1.46: true = mostra SOLO i post non scaricati (in errore) */
    val errorOnly: Boolean = false
)

class HistoryViewModel : ViewModel() {

    private val repo = SocialGrabApp.get().repository

    val filters = MutableStateFlow(HistoryFilters())

    /**
     * v1.1.51 (richiesta di Ale): i post riprovati dalla sezione "non
     * scaricati" NON escono dal filtro mentre scaricano (e nemmeno quando il
     * download riesce): restano al loro posto finche' Ale non esce dalla
     * sezione, cosi' vede cosa e' stato scaricato e lo puo' categorizzare.
     */
    private val retryingIds = MutableStateFlow<Set<Long>>(emptySet())

    val categories: StateFlow<List<String>> =
        repo.observeCategories()
            .map { cats -> cats.map { it.name } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val contents: StateFlow<List<ContentEntity>> =
        combine(repo.observeAll(), filters, retryingIds) { list, f, retrying ->
            list.filter { content ->
                (f.query.isBlank() || content.originalUrl.contains(f.query, true) ||
                    content.author.contains(f.query, true) ||
                    content.caption.contains(f.query, true) ||
                    content.categories.any { it.contains(f.query, true) }) &&
                    (f.platform == null || content.platform == f.platform) &&
                    (f.typeFilter == null || content.contentType.name == f.typeFilter) &&
                    (f.category == null ||
                        (f.category == "" && content.categories.isEmpty()) ||
                        (f.category != "" && content.categories.contains(f.category))) &&
                    (!f.errorOnly || content.status == ContentStatus.ERROR ||
                        retrying.contains(content.id))
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * v1.1.41 (richiesta di Ale: "se metto 2000 post scaricati diventa
     * pesantissima l'app... fai in modo che ne escano una ventina alla
     * volta... quando scendo giu' a tutto automatico se ne caricano altri
     * 20"): la cronologia mostra 20 post alla volta; arrivando in fondo
     * se ne aggiungono altri 20.
     */
    private val visibleCount = MutableStateFlow(20)
    val shown: StateFlow<List<ContentEntity>> =
        combine(contents, visibleCount) { list, n -> list.take(n) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * v1.1.41: chiamata dalla lista quando si arriva vicino al fondo.
     * v1.1.60 (richiesta di Ale: "continua a caricare tutti i post
     * insieme"): freno anti-cascata, massimo un blocco ogni 300ms: la
     * ricomposizione della lista non puo' piu' mitragliare loadMore e
     * sputare fuori tutti i post in un colpo solo.
     */
    private var lastLoadAt = 0L

    /**
     * v1.2.0: pulsante "Recupera nome account" nel dettaglio del post in
     * Cronologia: rilancia AuthorRecovery su quel post e aggiorna il DB.
     * La lista osserva il DB: il nome aggiornato appare da solo.
     */
    fun recoverAuthorNow(content: ContentEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val author = runCatching {
                com.socialgrab.app.extract.AuthorRecovery.recoverAuthor(
                    SocialGrabApp.get(),
                    content.originalUrl
                )
            }.getOrNull()
            if (!author.isNullOrBlank()) {
                runCatching { repo.updateAuthor(content.id, author) }
            }
        }
    }

    fun loadMore() {
        val now = System.currentTimeMillis()
        if (now - lastLoadAt < 300) return
        if (visibleCount.value < contents.value.size) {
            lastLoadAt = now
            visibleCount.value += 20
        }
    }

    fun setQuery(query: String) {
        filters.value = filters.value.copy(query = query)
        visibleCount.value = 20
    }

    fun setPlatform(platform: Platform?) {
        filters.value = filters.value.copy(platform = platform)
        visibleCount.value = 20
    }

    fun setType(type: String?) {
        filters.value = filters.value.copy(typeFilter = type)
        visibleCount.value = 20
    }

    /** v1.1.46: filtro dei soli post in errore (dal banner v1.1.50). */
    fun setErrorFilter(on: Boolean) {
        filters.value = filters.value.copy(errorOnly = on)
        // v1.1.51: uscendo dalla sezione dei non scaricati si puliscono i post
        // "pinnati": rientrandoci, quelli gia' scaricati non ricompaiono.
        if (!on) retryingIds.value = emptySet()
        visibleCount.value = 20
    }

    /**
     * v1.1.50 (richiesta di Ale): quanti post sono in errore ADESSO: se 0,
     * il banner rosso in Cronologia non compare proprio.
     */
    val errorCount: StateFlow<Int> =
        repo.observeAll()
            .map { list -> list.count { it.status == ContentStatus.ERROR } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** v1.1.50 (richiesta di Ale): a ogni apertura della Cronologia si riparte dalla prima pagina. */
    fun resetPagination() {
        visibleCount.value = 20
    }

    /** v1.1.50 (richiesta di Ale): categoria a TUTTI i post selezionati in Cronologia. */
    fun addCategoryToSelected(ids: List<Long>, category: String) {
        viewModelScope.launch { ids.forEach { repo.addToCategory(it, category) } }
    }

    /** v1.1.18: filtro per categoria (null = via, "" = senza categoria). */
    fun setCategory(category: String?) {
        filters.value = filters.value.copy(category = category)
        visibleCount.value = 20
    }

    /** v1.1.18: assegna/toglie categorie (tag multipli) a un contenuto. */
    fun setCategories(content: ContentEntity, categories: List<String>) {
        viewModelScope.launch { repo.setCategories(content.id, categories) }
    }

    fun delete(content: ContentEntity, deleteFiles: Boolean) {
        viewModelScope.launch { repo.delete(content.id, deleteFiles) }
    }

    /** FIX v1.1.21: cancellazione dei POST selezionati in Cronologia. */
    fun deleteSelected(ids: List<Long>, deleteFiles: Boolean) {
        viewModelScope.launch { ids.forEach { repo.delete(it, deleteFiles) } }
    }

    /**
     * v1.1.68 (richiesta di Ale): unisce i post selezionati dentro il PRIMO
     * selezionato: i file di tutti finiscono li', le informazioni restano
     * quelle del primo, gli altri post vengono eliminati.
     */
    fun mergeSelected(ids: List<Long>, onDone: (Boolean) -> Unit) {
        if (ids.size < 2) {
            onDone(false)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = repo.mergeInto(ids.first(), ids.drop(1))
            withContext(Dispatchers.Main) { onDone(ok) }
        }
    }

    /**
     * v1.1.36 (richiesta di Ale): cancella SOLO i file selezionati dentro un
     * post (es. 3 su 5) dall'archivio dell'app e, se chiesto, anche dalle
     * copie in Galleria/Download. Se la selezione copre TUTTI i file, il post
     * non ha piu' senso: lo elimina per intero. Ritorna il record aggiornato
     * (o null se il post e' stato eliminato) cosi' il dettaglio resta aperto
     * sui file rimasti.
     */
    fun deleteFiles(content: ContentEntity, paths: List<String>, deleteGallery: Boolean, onDone: (ContentEntity?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val allFiles = content.localPaths.filter { !it.endsWith("metadata.txt") }
            if (paths.size >= allFiles.size && allFiles.isNotEmpty()) {
                repo.delete(content.id, deleteFiles = true)
                withContext(Dispatchers.Main) { onDone(null) }
            } else {
                repo.deleteFiles(content.id, paths, deleteGallery)
                val updated = repo.getById(content.id)
                withContext(Dispatchers.Main) { onDone(updated) }
            }
        }
    }

    /**
     * FIX v1.1.16: salva in Galleria SOLO i file selezionati da Ale
     * (1, 3, 4... anche in un post da 20 foto).
     */
    /**
     * v1.1.18: categoryFolder = nome della categoria -> i file finiscono in
     * Galleria/SocialGrab/{categoria} sul telefono; null = cartella normale.
     */
    fun saveToGallery(
        content: ContentEntity,
        paths: List<String>,
        onDone: (String) -> Unit,
        categoryFolder: String? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = SocialGrabApp.get()
            var saved = 0
            var skipped = 0
            paths.forEach { path ->
                val file = java.io.File(path)
                if (!file.exists()) return@forEach
                val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
                val displayName = "SocialGrab_" +
                    content.author.ifBlank { "post" }.replace(Regex("[^A-Za-z0-9._-]"), "") +
                    "_${content.id}_${file.name}"
                runCatching {
                    if (MediaSaver.existingInGallery(app, displayName, isVideo) == null) {
                        MediaSaver.saveToGallery(app, file, isVideo, displayName, categoryFolder)
                    }
                    saved++
                }.onFailure { skipped++ }
            }
            if (saved > 0) repo.setSavedToGallery(content.id, true)
            val dest = if (categoryFolder != null) "Galleria/SocialGrab/$categoryFolder" else "Galleria/SocialGrab"
            val msg = if (skipped == 0) "Salvati $saved file in $dest"
            else "Salvati $saved file ($skipped non riusciti)"
            withContext(Dispatchers.Main) { onDone(msg) }
        }
    }

    fun clearAll() {
        viewModelScope.launch { repo.clearAll() }
    }

    /**
     * v1.2.6: registra la foto 4K prodotta dal Rendi 4K nel record del post
     * e consegna alla UI il record aggiornato (la nuova foto appare tra
     * le foto del post senza riaprire l'app).
     */
    fun addMediaPath(contentId: Long, path: String, onDone: (ContentEntity) -> Unit) {
        viewModelScope.launch {
            val updated = repo.addMediaPath(contentId, path)
            if (updated != null) withContext(Dispatchers.Main) { onDone(updated) }
        }
    }

    /**
     * v1.2.12 (richiesta di Ale): la foto 4K si registra SUBITO DOPO
     * l'originale nella lista dei file del post, non in coda.
     */
    fun addMediaPathAfter(contentId: Long, afterPath: String, path: String, onDone: (ContentEntity) -> Unit) {
        viewModelScope.launch {
            val updated = repo.addMediaPathAfter(contentId, afterPath, path)
            if (updated != null) withContext(Dispatchers.Main) { onDone(updated) }
        }
    }

    /**
     * FIX v1.1.46 (richiesta di Ale): il Riprova della Cronologia resetta
     * lo STESSO record (come in Home): niente piu' record duplicati che
     * lasciano l'errore vecchio in lista per sempre.
     */
    fun retryDownload(content: ContentEntity) {
        // v1.1.51 (richiesta di Ale): il Riprova partito dalla sezione dei
        // non scaricati NON tocca piu' il filtro: il post resta al suo posto
        // mentre scarica e NON sparisce nemmeno se il download riesce: ci
        // resta finche' Ale non esce dalla sezione e ci rientra.
        if (filters.value.errorOnly) {
            retryingIds.value = retryingIds.value + content.id
        }
        viewModelScope.launch {
            val giaInCorso = contents.value.any {
                it.originalUrl == content.originalUrl && (
                    it.status == ContentStatus.QUEUED ||
                        it.status == ContentStatus.EXTRACTING ||
                        it.status == ContentStatus.DOWNLOADING
                    )
            }
            if (giaInCorso) return@launch
            // v1.2.21: per i PROFILI il Riprova NON resetta il riquadro:
            // prima riscansiona e mostra il dialog (come in Home)
            if (content.contentType == com.socialgrab.app.data.ContentType.PROFILE) {
                scanProfilePerDialog("Riprova", content)
                return@launch
            }
            repo.updateExtraction(
                content.id, ContentStatus.QUEUED, null, emptyList(), null,
                content.contentType, content.caption, content.author,
                content.postedAt, content.likes, false
            )
            DownloadScheduler.enqueue(SocialGrabApp.get(), content.id, content.originalUrl)
        }
    }

    /**
     * v1.2.19 (richiesta di Ale): "Controlla aggiornamenti" sul record di un
     * profilo gia' salvato (dal dettaglio in Cronologia): ri-scan del profilo
     * sullo STESSO record mantenendo i file che ci sono gia' (niente doppioni:
     * il manifest li salta), e il worker notifica quanti file NUOVI sono
     * arrivati (o "niente di nuovo").
     */
    fun checkProfileUpdates(content: ContentEntity) {
        scanProfilePerDialog("Controlla aggiornamenti", content)
    }

    /**
     * v1.2.21 (richiesta di Ale): come in Home, il Controlla aggiornamenti
     * NON rilancia il grabber alla cieca: prima RISCANSIONA il profilo e
     * mostra il dialog coi conteggi freschi (recordId del riquadro nel bus:
     * MainActivity mette il bottone "Si', aggiorna" che chiama la
     * confirmProfileRetry della HomeViewModel sullo stesso record).
     */
    fun scanProfilePerDialog(titolo: String, content: ContentEntity) {
        viewModelScope.launch {
            val giaInCorso = contents.value.any {
                it.id == content.id && (
                    it.status == ContentStatus.QUEUED ||
                        it.status == ContentStatus.EXTRACTING ||
                        it.status == ContentStatus.DOWNLOADING
                    )
            }
            if (giaInCorso) return@launch
            if (!profileScanning.compareAndSet(false, true)) {
                com.socialgrab.app.core.AppLogger.log("HISTORY", "Scansione profilo gia' in corso: aspetto")
                return@launch
            }
            try {
                com.socialgrab.app.core.AppLogger.log(
                    "HISTORY",
                    "${titolo}: riscansiono il profilo #${content.id} per il dialog"
                )
                val scan = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    com.socialgrab.app.extract.ProfileGrabber.scan(SocialGrabApp.get(), content.originalUrl)
                }
                com.socialgrab.app.ui.home.ContentFocusBus.requestProfileAsk(scan, content.originalUrl, content.id)
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                throw ce
            } catch (e: Exception) {
                com.socialgrab.app.core.AppLogger.log(
                    "HISTORY",
                    "Profilo non leggibile: ${e.message ?: e.javaClass.simpleName}"
                )
            } finally {
                profileScanning.set(false)
            }
        }
    }

    // v1.2.21: anti-doppio per la scansione profilo dalla Cronologia
    private val profileScanning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * v1.1.51 (richiesta di Ale): pulsante "RIPROVA TUTTI" nella sezione dei
     * non scaricati: rimette in coda TUTTI i post in errore in un colpo, il
     * primo parte subito e gli altri dietro in coda, come il singolo Riprova.
     */
    fun retryAll() {
        viewModelScope.launch {
            val all = repo.observeAll().first()
            val errors = all.filter { it.status == ContentStatus.ERROR }
            if (errors.isEmpty()) return@launch
            if (filters.value.errorOnly) {
                retryingIds.value = retryingIds.value + errors.map { it.id }.toSet()
            }
            val inCorso = mutableSetOf<String>()
            for (e in errors) {
                if (!inCorso.add(e.originalUrl)) continue
                repo.updateExtraction(
                    e.id, ContentStatus.QUEUED, null, emptyList(), null,
                    e.contentType, e.caption, e.author,
                    e.postedAt, e.likes, false
                )
                DownloadScheduler.enqueue(SocialGrabApp.get(), e.id, e.originalUrl)
            }
        }
    }
}
