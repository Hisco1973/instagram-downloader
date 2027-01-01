package com.socialgrab.app.ui.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.extract.LinkParser
import com.socialgrab.app.save.MediaSaver
import com.socialgrab.app.work.DownloadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

sealed class HomeEvent {
    data class Message(val text: String) : HomeEvent()
    data object RequestWritePermission : HomeEvent()
    data class ConfirmDuplicate(val action: PendingSave, val fileName: String) : HomeEvent()
    data class ConfirmDelete(val content: ContentEntity) : HomeEvent()
    /** v1.1.18: chiedi se salvare anche nella cartella della categoria */
    data class AskCategoryFolder(val content: ContentEntity) : HomeEvent()
    /** v1.1.41: il link e' gia' stato scaricato in passato (anche mesi fa) */
    data class AlreadyDownloaded(val existing: ContentEntity, val url: String) : HomeEvent()
}

enum class PendingSave { GALLERY, DOWNLOADS }

class HomeViewModel : ViewModel() {

    private val app = SocialGrabApp.get()
    private val repo = app.repository

    val link = MutableStateFlow("")

    private val _events = MutableSharedFlow<HomeEvent>()
    val events: SharedFlow<HomeEvent> = _events

    private val pendingSave = MutableStateFlow<Pair<ContentEntity, PendingSave>?>(null)
    private val pendingDelete = MutableStateFlow<ContentEntity?>(null)
    /**
     * v1.1.74 (richiesta di Ale): UNA scansione profilo alla volta. Nel log
     * del 29/12 tre Scarica di fila partivano in TRE scansioni parallele che
     * si pestavano i piedi: il secondo Scarica adesso risponde "sto gia'
     * leggendo" e non spara altre richieste.
     */
    private val profileScanning = java.util.concurrent.atomic.AtomicBoolean(false)
    /** v1.1.18: true = salva in Galleria/SocialGrab/{categoria} sul telefono */
    private var pendingUseCategoryFolder = false

    /**
     * v1.1.50 (richiesta di Ale): la Home non mostra piu' solo gli ultimi
     * 10 post: li mostra TUTTI, 10 alla volta (scroll infinito). A ogni
     * ritorno sulla tab il contatore si resetta: lista sempre leggera.
     */
    val recent: StateFlow<List<ContentEntity>> =
        repo.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _visibleCount = MutableStateFlow(10)
    val visibleCount: StateFlow<Int> = _visibleCount

    /** v1.1.50: chiamata dalla lista quando si arriva vicino al fondo. */
    fun loadMore() {
        if (_visibleCount.value < recent.value.size) _visibleCount.value += 10
    }

    /** v1.1.50: reset del caricamento infinito (cambio tab / ritorno in Home). */
    fun resetPagination() {
        _visibleCount.value = 10
    }

    /** v1.1.50: le categorie di Ale (chip nei riquadri + dialog selezione). */
    val categories: StateFlow<List<String>> =
        repo.observeCategories()
            .map { cats -> cats.map { it.name } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** v1.1.50: chip del riquadro: aggiunge la categoria, o la toglie se c'e' gia'. */
    fun toggleCategory(content: ContentEntity, category: String) {
        viewModelScope.launch {
            if (content.categories.contains(category)) {
                repo.setCategories(content.id, content.categories - category)
            } else {
                repo.addToCategory(content.id, category)
            }
        }
    }

    /** v1.1.50 (richiesta di Ale): categoria a TUTTI i post selezionati in un colpo. */
    fun addCategoryToSelected(ids: List<Long>, category: String) {
        viewModelScope.launch { ids.forEach { repo.addToCategory(it, category) } }
    }

    init {
        viewModelScope.launch {
            SharedLinkBus.accepted.collect { url ->
                if (!url.isNullOrBlank()) {
                    link.value = url
                    SharedLinkBus.accepted.value = null
                }
            }
        }
    }

    fun onLinkChange(value: String) { link.value = value }

    /**
     * v1.2.0 (richiesta di Ale): pulsante "Recupera nome" nel dettaglio del
     * post quando il nome dell account non e arrivato ne con l estrazione
     * ne col recupero automatico a fine download: retry manuale che rilancia
     * AuthorRecovery SU QUEL post e aggiorna la scheda (la lista osserva il
     * DB, il nome aggiornato appare da solo in Home e in Cronologia).
     */
    fun recoverAuthorNow(content: ContentEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            _events.emit(HomeEvent.Message("Recupero il nome dell account..."))
            val author = runCatching {
                com.socialgrab.app.extract.AuthorRecovery.recoverAuthor(app, content.originalUrl)
            }.getOrNull()
            if (author.isNullOrBlank()) {
                _events.emit(HomeEvent.Message("Nome non recuperato: il server non lo serve per questo post"))
            } else {
                runCatching { repo.updateAuthor(content.id, author) }
                _events.emit(HomeEvent.Message("Nome recuperato: $author"))
            }
        }
    }

    fun linkInfo() = link.value.trim().let { LinkParser.infoFor(it) }

    fun startDownload() {
        com.socialgrab.app.core.AppLogger.log("HOME", "Pulsante Scarica premuto, link='${link.value.take(200)}'")
        val url = LinkParser.firstUrlIn(link.value) ?: run {
            viewModelScope.launch { _events.emit(HomeEvent.Message("Incolla prima un link valido")) }
            return
        }
        val info = LinkParser.infoFor(url) ?: run {
            viewModelScope.launch { _events.emit(HomeEvent.Message("Link non supportato: usa Instagram, Threads o TikTok")) }
            return
        }
        viewModelScope.launch {
            // FIX v1.1.25 (dal log di Ale: Thread JobCancellationException a
            // raffica): se questo identico link e' gia' in coda/in corso non
            // ne creo un altro. Due estrazioni parallele dello stesso post si
            // contendevano la WebView e WorkManager cancellava/rischedulava
            // i job all'infinito (la lentezza "da morte" di Threads).
            val giaInCorso = recent.value.any {
                it.originalUrl == url && (
                    it.status == ContentStatus.QUEUED ||
                        it.status == ContentStatus.EXTRACTING ||
                        it.status == ContentStatus.DOWNLOADING
                    )
            }
            if (giaInCorso) {
                com.socialgrab.app.core.AppLogger.log("HOME", "Link gia' in corso, niente duplicato")
                _events.emit(HomeEvent.Message("Questo link e' gia' in corso: aspetta che finisca"))
                return@launch
            }
            // v1.1.41 (richiesta di Ale): "se condivido o inserisco un link
            // deve controllare se l'ho gia' scaricato prima, anche se l'ho
            // messo 3 mesi prima": cerca in TUTTA la cronologia un post con
            // lo stesso link (senza parametri) gia' salvato con i file.
            val giaScaricato = repo.findAlreadyDownloaded(url)
            if (giaScaricato != null) {
                com.socialgrab.app.core.AppLogger.log("HOME", "Post gia' scaricato in passato (id=${giaScaricato.id}): chiedo ad Ale")
                _events.emit(HomeEvent.AlreadyDownloaded(giaScaricato, url))
                return@launch
            }
            // v1.1.73 (richiesta di Ale): link di PROFILO intero -> prima la
            // scansione (quanti post, storie, evidenze, foto profilo), poi
            // la domanda: SOLO al Si' nasce il riquadro, al No niente
            if (info.contentType == com.socialgrab.app.data.ContentType.PROFILE) {
                // v1.1.74: anti-doppio: una scansione alla volta
                if (!profileScanning.compareAndSet(false, true)) {
                    com.socialgrab.app.core.AppLogger.log("HOME", "Scansione profilo gia' in corso: il secondo Scarica non parte")
                    _events.emit(HomeEvent.Message("Sto gia' leggendo il profilo, aspetta che finisca"))
                    return@launch
                }
                try {
                    _events.emit(HomeEvent.Message("Leggo il profilo, un attimo..."))
                    val scan = try {
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            com.socialgrab.app.extract.ProfileGrabber.scan(app, url)
                        }
                    } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        _events.emit(
                            HomeEvent.Message("Profilo non leggibile: " + (e.message ?: e.javaClass.simpleName))
                        )
                        return@launch
                    }
                    // v1.1.74 (richiesta di Ale: "se l'app e' aperta ovunque
                    // sono mi esce sta dialogo, se sta in background mi esce
                    // la notifica che se la clicco apro l'app e mi esce sta
                    // dialogo"): il risultato va sul BUS (StateFlow, non si
                    // perde), lo raccoglie MainActivity che e' composta
                    // SEMPRE, sopra qualsiasi schermata
                    com.socialgrab.app.ui.home.ContentFocusBus.requestProfileAsk(scan, url)
                } finally {
                    profileScanning.set(false)
                }
                return@launch
            }
            doStart(url)
        }
    }

    /**
     * v1.1.41: avvia davvero il download (dal pulsante Scarica o dallo
     * "Scarica comunque" del dialog "Gia' scaricato") e chiede alla Home
     * di focalizzarsi sul post nuovo appena partito.
     */
    private fun doStart(url: String) {
        viewModelScope.launch {
            val info = LinkParser.infoFor(url) ?: run {
                _events.emit(HomeEvent.Message("Link non supportato: usa Instagram, Threads o TikTok"))
                return@launch
            }
            val id = repo.createQueued(url, info.platform, info.contentType)
            DownloadScheduler.enqueue(app, id, url)
            link.value = ""
            // v1.1.41 (richiesta di Ale): focus sul nuovo download
            SharedLinkBus.requestFocusOnNewDownload()
            _events.emit(HomeEvent.Message("Download avviato"))
        }
    }

    /** v1.1.41: "Scarica comunque" dal dialog "Gia' scaricato" */
    fun confirmDownloadAnyway(url: String) {
        doStart(url)
    }

    /**
     * v1.1.73: "Si', scarica tutto" del dialog del profilo: nasce il riquadro
     * unico (contentType PROFILE) e parte il grabber.
     */
    fun confirmProfileDownload(url: String) {
        doStart(url)
    }

    /**
     * v1.1.73: "Riprova i falliti" del riquadro profilo: il riquadro NON si
     * resetta (i file gia' scaricati restano), si rilancia il grabber sullo
     * STESSO record: il manifest salta i gia' scaricati e riprova i falliti.
     */
    fun retryProfile(content: ContentEntity) {
        scanProfilePerDialog("Riprova i falliti", content)
    }

    /**
     * v1.2.21 (richiesta di Ale): Riprova/Controlla aggiornamenti su un
     * riquadro PROFILO non rilanciano il grabber alla cieca: prima
     * RISCANSIONANO il profilo (conteggi freschi di post/storie/evidenze)
     * e mostrano il dialog con l'id del riquadro: al "Si', aggiorna" si
     * aggiorna QUEL riquadro, al No/non succede niente.
     */
    fun scanProfilePerDialog(titolo: String, content: ContentEntity) {
        viewModelScope.launch {
            val giaInCorso = recent.value.any {
                it.id == content.id && (
                    it.status == ContentStatus.QUEUED ||
                        it.status == ContentStatus.EXTRACTING ||
                        it.status == ContentStatus.DOWNLOADING
                    )
            }
            if (giaInCorso) {
                _events.emit(HomeEvent.Message("Questo profilo e' gia' in corso: aspetta che finisca"))
                return@launch
            }
            if (!profileScanning.compareAndSet(false, true)) {
                _events.emit(HomeEvent.Message("Sto gia' leggendo il profilo, aspetta che finisca"))
                return@launch
            }
            try {
                _events.emit(HomeEvent.Message(titolo + ": leggo il profilo, un attimo..."))
                val scan = try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        com.socialgrab.app.extract.ProfileGrabber.scan(app, content.originalUrl)
                    }
                } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    _events.emit(
                        HomeEvent.Message("Profilo non leggibile: " + (e.message ?: e.javaClass.simpleName))
                    )
                    return@launch
                }
                com.socialgrab.app.ui.home.ContentFocusBus.requestProfileAsk(scan, content.originalUrl, content.id)
            } finally {
                profileScanning.set(false)
            }
        }
    }

    /**
     * v1.2.21: "Si', aggiorna" del dialog su un riquadro profilo esistente:
     * il riquadro NON si resetta (i file gia' scaricati restano nel DB),
     * si rimette in coda lo STESSO record: il manifest salta i gia'
     * scaricati e l'avatar si riscarica SOLO se e' cambiato.
     */
    fun confirmProfileRetry(recordId: Long, url: String) {
        viewModelScope.launch {
            val content = repo.getById(recordId) ?: run {
                _events.emit(HomeEvent.Message("Riquadro non trovato: scarico il profilo da zero"))
                doStart(url)
                return@launch
            }
            com.socialgrab.app.core.AppLogger.log("HOME", "Aggiorno il profilo #${content.id} nello stesso riquadro")
            repo.updateExtraction(
                content.id, ContentStatus.QUEUED, null, content.localPaths, content.thumbnailPath,
                content.contentType, content.caption, content.author,
                content.postedAt, content.likes, false
            )
            DownloadScheduler.enqueue(app, content.id, url)
            _events.emit(HomeEvent.Message("Aggiornamento avviato nello stesso riquadro"))
        }
    }

    /**
     * FIX v1.1.27 (richiesta di Ale: "quando clicco riprova non deve generarmi
     * un altro riquadro"): il pulsante Riprova RESETTA lo stesso record
     * (status in coda, errore e file puliti) e riavvia il download sullo
     * STESSO riquadro dove si e' cliccato, senza crearne uno nuovo.
     */
    fun retryDownload(content: ContentEntity) {
        viewModelScope.launch {
            val giaInCorso = recent.value.any {
                it.originalUrl == content.originalUrl && (
                    it.status == ContentStatus.QUEUED ||
                        it.status == ContentStatus.EXTRACTING ||
                        it.status == ContentStatus.DOWNLOADING
                    )
            }
            if (giaInCorso) {
                _events.emit(HomeEvent.Message("Questo link e' gia' in corso: aspetta che finisca"))
                return@launch
            }
            // v1.2.21: per i PROFILI il Riprova NON resetta il riquadro:
            // prima riscansiona e chiede (il grabber da solo deciderebbe lui
            // cosa e' nuovo); il reset resta per post/reel/storie/evidenze
            if (content.contentType == com.socialgrab.app.data.ContentType.PROFILE) {
                scanProfilePerDialog("Riprova", content)
                return@launch
            }
            com.socialgrab.app.core.AppLogger.log(
                "HOME",
                "Riprova nello STESSO riquadro #${content.id}: reset del record e riavvio (${content.originalUrl.take(120)})"
            )
            // Reset dello stesso record: torna "in coda" nel riquadro di prima
            // (caption/autore/data restano, i file vecchi si tolgono dalla card)
            repo.updateExtraction(
                content.id, ContentStatus.QUEUED, null, emptyList(), null,
                content.contentType, content.caption, content.author,
                content.postedAt, content.likes, false
            )
            DownloadScheduler.enqueue(app, content.id, content.originalUrl)
            _events.emit(HomeEvent.Message("Riprova avviata nello stesso riquadro"))
        }
    }

    fun save(content: ContentEntity, target: PendingSave) {
        if (content.status != ContentStatus.SAVED_LOCALLY || content.localPaths.isEmpty()) {
            viewModelScope.launch { _events.emit(HomeEvent.Message("Il contenuto non e' ancora in archivio")) }
            return
        }
        if (!MediaSaver.hasWritePermission(app)) {
            viewModelScope.launch { _events.emit(HomeEvent.RequestWritePermission) }
            return
        }
        pendingSave.value = content to target
        // v1.1.18 (richiesta di Ale): se il post ha una categoria, chiedi se
        // creare la cartella anche SUL TELEFONO (es. Pictures/SocialGrab/Sfondi 4K)
        if (target == PendingSave.GALLERY && content.categories.isNotEmpty()) {
            pendingUseCategoryFolder = false
            viewModelScope.launch { _events.emit(HomeEvent.AskCategoryFolder(content)) }
            return
        }
        checkDuplicates(content, target)
    }

    /** Risposta di Ale alla domanda sulla cartella della categoria. */
    fun saveFolderChoice(useFolder: Boolean) {
        val pair = pendingSave.value ?: return
        pendingUseCategoryFolder = useFolder
        checkDuplicates(pair.first, pair.second)
    }

    private fun checkDuplicates(content: ContentEntity, target: PendingSave) {
        viewModelScope.launch(Dispatchers.IO) {
            val pair = pendingSave.value ?: return@launch
            val file = File(content.localPaths.first())
            val displayName = buildDisplayName(content, file)
            val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
            val duplicate = when (target) {
                PendingSave.GALLERY -> MediaSaver.existingInGallery(app, displayName, isVideo) != null
                PendingSave.DOWNLOADS -> MediaSaver.existingInDownloads(app, displayName) != null
            }
            if (duplicate) {
                _events.emit(HomeEvent.ConfirmDuplicate(target, displayName))
            } else {
                performSave(content, target)
            }
        }
    }

    fun confirmDuplicate(overwrite: Boolean) {
        val pair = pendingSave.value ?: return
        pendingSave.value = null
        if (overwrite) performSave(pair.first, pair.second)
    }

    private fun performSave(content: ContentEntity, target: PendingSave) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                var saved = 0
                content.localPaths.filter { !it.endsWith("metadata.txt") }.forEachIndexed { index, path ->
                    val file = File(path)
                    val display = buildDisplayName(content, file, index)
                    val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
                    if (target == PendingSave.GALLERY) MediaSaver.existingInGallery(app, display, isVideo)?.let { MediaSaver.deleteByUri(app, it) }
                    if (target == PendingSave.DOWNLOADS) MediaSaver.existingInDownloads(app, display)?.let { MediaSaver.deleteByUri(app, it) }
                    when (target) {
                        PendingSave.GALLERY -> MediaSaver.saveToGallery(
                            app, file,
                            file.extension.equals("mp4", true) || file.extension.equals("webm", true),
                            display,
                            if (pendingUseCategoryFolder) content.categories.firstOrNull() else null
                        )
                        PendingSave.DOWNLOADS -> MediaSaver.saveToDownloads(app, file, display)
                    }
                    saved++
                }
                val metadataName = "metadata_${content.platform.name.lowercase()}_${content.author.ifBlank { "autore" }}.txt"
                MediaSaver.saveMetadata(app, metadataText(content), metadataName)
                when (target) {
                    PendingSave.GALLERY -> repo.setSavedToGallery(content.id, true)
                    PendingSave.DOWNLOADS -> repo.setSavedToDownloads(content.id, true)
                }
                val folder = if (target == PendingSave.GALLERY && pendingUseCategoryFolder)
                    "/SocialGrab/" + content.categories.firstOrNull().orEmpty()
                else ""
                _events.emit(
                    HomeEvent.Message(
                        if (target == PendingSave.GALLERY) "Salvati $saved media in Galleria$folder"
                        else "Salvati $saved media in Download"
                    )
                )
            } catch (e: Exception) {
                _events.emit(HomeEvent.Message("Salvataggio non riuscito: ${e.message ?: "errore"}"))
            }
        }
    }

    /**
     * FIX v1.1.45 (richiesta di Ale): la X rossa nel post che sta scaricando:
     * abbandona QUEL download (il worker si ferma, il prossimo in coda parte)
     * e il record torna in errore "interrotto", col Riprova pronto.
     */
    fun cancelDownload(content: ContentEntity) {
        viewModelScope.launch {
            runCatching {
                androidx.work.WorkManager.getInstance(app)
                    .cancelUniqueWork("download_" + content.id)
            }
            runCatching {
                repo.updateExtraction(
                    content.id, ContentStatus.ERROR,
                    "Interrotto da te: premi Riprova per rimetterlo in coda",
                    emptyList(), null,
                    com.socialgrab.app.data.ContentType.UNKNOWN,
                    "", content.author ?: "", "", 0, false
                )
            }
        }
    }

    /**
     * v1.2.6: registra la foto 4K prodotta dal Rendi 4K nel record del post
     * della Home (la chiama la UI quando l'elaborazione e' finita).
     */
    fun addMediaPath(contentId: Long, path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.addMediaPath(contentId, path)
        }
    }

    /**
     * v1.2.12 (richiesta di Ale): la foto 4K si registra SUBITO DOPO
     * l'originale nella lista dei file del post, non in coda.
     */
    fun addMediaPathAfter(contentId: Long, afterPath: String, path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.addMediaPathAfter(contentId, afterPath, path)
        }
    }

    fun clearLog(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            com.socialgrab.app.core.AppLogger.clear(context)
            _events.emit(HomeEvent.Message("Log diagnostico svuotato"))
        }
    }

    /** Salva in Galleria un singolo file del contenuto. */
    fun saveSingleFile(content: ContentEntity, path: String) {
        if (!MediaSaver.hasWritePermission(app)) {
            viewModelScope.launch { _events.emit(HomeEvent.RequestWritePermission) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = java.io.File(path)
                val isVideo = file.extension.equals("mp4", true) || file.extension.equals("webm", true)
                val display = buildDisplayName(content, file, content.localPaths.indexOf(path))
                MediaSaver.existingInGallery(app, display, isVideo)?.let { MediaSaver.deleteByUri(app, it) }
                MediaSaver.saveToGallery(app, file, isVideo, display)
                _events.emit(HomeEvent.Message("File salvato in Galleria"))
                com.socialgrab.app.core.AppLogger.log("HOME", "Singolo file salvato in galleria: $path")
            } catch (e: Exception) {
                com.socialgrab.app.core.AppLogger.log("HOME", "Salvataggio singolo fallito: ${e.message}")
                _events.emit(HomeEvent.Message("Salvataggio non riuscito: ${e.message}"))
            }
        }
    }

    fun deleteSelected(ids: List<Long>, deleteFiles: Boolean) {
        viewModelScope.launch {
            ids.forEach { repo.delete(it, deleteFiles = deleteFiles) }
            _events.emit(
                HomeEvent.Message(
                    "Eliminati ${ids.size} contenuti" + if (deleteFiles) " (con file)" else " (file conservati)"
                )
            )
        }
    }

    fun askDelete(content: ContentEntity) {
        pendingDelete.value = content
        viewModelScope.launch { _events.emit(HomeEvent.ConfirmDelete(content)) }
    }

    /**
     * FIX v1.1.17: deleteFiles = true -> cancella post + file originali,
     * false -> cancella SOLO il post (i file restano sul telefono),
     * null -> annullato, non fare niente.
     */
    fun confirmDelete(deleteFiles: Boolean?) {
        val content = pendingDelete.value ?: return
        pendingDelete.value = null
        if (deleteFiles != null) {
            viewModelScope.launch { repo.delete(content.id, deleteFiles = deleteFiles) }
        }
    }

    /**
     * v1.1.36 (richiesta di Ale): cancella SOLO i file selezionati dentro un
     * post (es. 3 su 5). Se la selezione copre TUTTI i file, il post non ha
     * piu' senso: lo elimina per intero (con le copie in galleria).
     */
    fun deleteFiles(content: ContentEntity, paths: List<String>, deleteGallery: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val allFiles = content.localPaths.filter { !it.endsWith("metadata.txt") }
            if (paths.size >= allFiles.size && allFiles.isNotEmpty()) {
                repo.delete(content.id, deleteFiles = true)
                _events.emit(HomeEvent.Message("Post eliminato: tutti i file cancellati"))
            } else {
                val ok = repo.deleteFiles(content.id, paths, deleteGallery)
                _events.emit(
                    HomeEvent.Message(
                        if (ok) "Eliminati ${paths.size} file dall'archivio" +
                            (if (deleteGallery) " e dalle copie in Galleria" else "")
                        else "Nessun file eliminato"
                    )
                )
            }
        }
    }

    private fun metadataText(content: ContentEntity): String = buildString {
        appendLine("URL originale: ${content.originalUrl}")
        appendLine("Piattaforma: ${content.platform.name.lowercase()}")
        appendLine("Autore: ${content.author}")
        appendLine("Data del post: ${content.postedAt}")
        appendLine("Like: ${content.likes}")
        appendLine("Tipo: ${content.contentType.name.lowercase()}")
        // FIX v1.1.32: riga del metodo di scaricamento (nativo o sito di
        // download) e dei metodi falliti, al posto del vecchio "servizio esterno"
        appendLine("Metodo di scaricamento: ${content.method.ifBlank { "nativo" }}")
        if (content.failedMethods.isNotEmpty()) {
            appendLine("Metodi falliti prima di questo: ${content.failedMethods.joinToString(", ")}")
        }
        // v1.1.74 (richiesta di Ale): il download ha usato il SUO account?
        appendLine("Il tuo account: " + if (content.accountUsed) "USATO per scaricare" else "non usato (tutto anonimo)")
        appendLine("Didascalia:")
        appendLine(content.caption)
    }

    private fun buildDisplayName(content: ContentEntity, file: File, index: Int = 0): String {
        val platform = content.platform.name.lowercase()
        val author = content.author.ifBlank { "autore" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val date = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ITALY).format(java.util.Date(content.createdAt))
        val suffix = if (content.localPaths.size > 1) "_${index + 1}" else ""
        return "${platform}_${author}_${date}${suffix}.${file.extension}"
    }
}
