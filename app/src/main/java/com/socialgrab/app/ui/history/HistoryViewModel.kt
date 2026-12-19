package com.socialgrab.app.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.Platform
import com.socialgrab.app.save.MediaSaver
import com.socialgrab.app.work.DownloadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HistoryFilters(
    val query: String = "",
    val platform: Platform? = null,
    val typeFilter: String? = null
)

class HistoryViewModel : ViewModel() {

    private val repo = SocialGrabApp.get().repository

    val filters = MutableStateFlow(HistoryFilters())

    val contents: StateFlow<List<ContentEntity>> =
        combine(repo.observeAll(), filters) { list, f ->
            list.filter { content ->
                (f.query.isBlank() || content.originalUrl.contains(f.query, true) ||
                    content.author.contains(f.query, true)) &&
                    (f.platform == null || content.platform == f.platform) &&
                    (f.typeFilter == null || content.contentType.name == f.typeFilter)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setQuery(query: String) {
        filters.value = filters.value.copy(query = query)
    }

    fun setPlatform(platform: Platform?) {
        filters.value = filters.value.copy(platform = platform)
    }

    fun setType(type: String?) {
        filters.value = filters.value.copy(typeFilter = type)
    }

    fun delete(content: ContentEntity, deleteFiles: Boolean) {
        viewModelScope.launch { repo.delete(content.id, deleteFiles) }
    }

    /**
     * FIX v1.1.16: salva in Galleria SOLO i file selezionati da Ale
     * (1, 3, 4... anche in un post da 20 foto).
     */
    fun saveToGallery(content: ContentEntity, paths: List<String>, onDone: (String) -> Unit) {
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
                        MediaSaver.saveToGallery(app, file, isVideo, displayName)
                    }
                    saved++
                }.onFailure { skipped++ }
            }
            if (saved > 0) repo.setSavedToGallery(content.id, true)
            val msg = if (skipped == 0) "Salvati $saved file in Galleria/SocialGrab"
            else "Salvati $saved file ($skipped non riusciti)"
            withContext(Dispatchers.Main) { onDone(msg) }
        }
    }

    fun clearAll() {
        viewModelScope.launch { repo.clearAll() }
    }

    fun reload(content: ContentEntity) {
        viewModelScope.launch {
            val id = repo.createQueued(content.originalUrl, content.platform, content.contentType)
            DownloadScheduler.enqueue(SocialGrabApp.get(), id, content.originalUrl, useExternal = false)
        }
    }
}
