package com.socialgrab.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

class ContentRepository(private val context: Context) {
    private val dao = AppDatabase.get(context).contentDao()

    fun observeAll(): Flow<List<ContentEntity>> = dao.observeAll()
    fun observeRecent(): Flow<List<ContentEntity>> = dao.observeRecent()

    suspend fun getById(id: Long): ContentEntity? = dao.getById(id)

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

    suspend fun setSavedToGallery(id: Long, saved: Boolean) = dao.setSavedToGallery(id, saved)
    suspend fun setSavedToDownloads(id: Long, saved: Boolean) = dao.setSavedToDownloads(id, saved)

    suspend fun delete(id: Long) {
        val entity = dao.getById(id) ?: return
        withContext(Dispatchers.IO) {
            entity.localPaths.forEach { path ->
                runCatching { File(path).takeIf { it.exists() }?.delete() }
            }
            entity.thumbnailPath?.let {
                runCatching { File(it).takeIf { it.exists() }?.delete() }
            }
        }
        dao.deleteById(id)
    }

    suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            File(context.filesDir, "media").deleteRecursively()
        }
        dao.clearAll()
    }
}
