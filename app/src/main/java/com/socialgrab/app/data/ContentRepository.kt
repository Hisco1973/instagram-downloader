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
            if (deleteFiles) {
                entity.localPaths.forEach { path ->
                    runCatching { File(path).takeIf { it.exists() }?.delete() }
                }
                // Svuota anche la cartella del record (metadata.txt, thumbnail.jpg,
                // eventuali file rimasti): SOLO i file di questo post
                entity.localPaths.firstOrNull()?.let { first ->
                    File(first).parentFile?.takeIf { it.isDirectory }?.deleteRecursively()
                }
            }
        }
        dao.deleteById(id)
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

    suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            File(context.filesDir, "media").deleteRecursively()
            File(context.filesDir, "thumbs").deleteRecursively()
        }
        dao.clearAll()
    }
}
