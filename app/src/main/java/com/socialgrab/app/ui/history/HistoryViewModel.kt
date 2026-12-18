package com.socialgrab.app.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.Platform
import com.socialgrab.app.work.DownloadScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

    fun delete(content: ContentEntity) {
        viewModelScope.launch { repo.delete(content.id) }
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
