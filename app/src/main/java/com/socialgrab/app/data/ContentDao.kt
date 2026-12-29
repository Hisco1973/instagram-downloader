package com.socialgrab.app.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ContentDao {
    @Insert
    suspend fun insert(content: ContentEntity): Long

    @Update
    suspend fun update(content: ContentEntity)

    @Query("SELECT * FROM contents ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ContentEntity>>

    @Query("SELECT * FROM contents ORDER BY createdAt DESC LIMIT 10")
    fun observeRecent(): Flow<List<ContentEntity>>

    @Query("SELECT * FROM contents WHERE id = :id")
    suspend fun getById(id: Long): ContentEntity?

    @Query("SELECT * FROM contents ORDER BY createdAt DESC")
    suspend fun getAllOnce(): List<ContentEntity>

    // v1.1.41 (richiesta di Ale): cerca se un link e' gia' stato scaricato
    // in passato (anche mesi prima) confrontando il prefisso dell'URL senza
    // parametri di tracking
    @Query("SELECT * FROM contents WHERE originalUrl LIKE :prefix || '%' ORDER BY createdAt DESC LIMIT 5")
    suspend fun findByUrlPrefix(prefix: String): List<ContentEntity>

    @Query("UPDATE contents SET status = :status, errorMessage = :error, localPaths = :paths, thumbnailPath = :thumb, contentType = :type, caption = :caption, author = :author, postedAt = :postedAt, likes = :likes, viaExternal = :viaExternal WHERE id = :id")
    suspend fun updateExtraction(id: Long, status: ContentStatus, error: String?, paths: List<String>, thumb: String?, type: ContentType, caption: String, author: String, postedAt: String, likes: Long, viaExternal: Boolean)

    // v1.1.32 (richiesta di Ale): metodo con cui il download e' riuscito
    // ("nativo" o "sito: host") + lista dei metodi falliti prima di quello
    @Query("UPDATE contents SET method = :method, failedMethods = :failed WHERE id = :id")
    suspend fun updateMethod(id: Long, method: String, failed: List<String>)

    // v1.1.73 (richiesta di Ale): resoconto degli elementi del profilo non
    // scaricati ("url|motivo") + recupero del nome account a scarico finito
    @Query("UPDATE contents SET failedItems = :items WHERE id = :id")
    suspend fun updateFailedItems(id: Long, items: List<String>)

    @Query("UPDATE contents SET author = :author WHERE id = :id")
    suspend fun updateAuthor(id: Long, author: String)

    // v1.1.74 (richiesta di Ale): il post e' stato scaricato col SUO account?
    @Query("UPDATE contents SET accountUsed = :used WHERE id = :id")
    suspend fun updateAccountUsed(id: Long, used: Boolean)

    @Query("UPDATE contents SET savedToGallery = :saved WHERE id = :id")
    suspend fun setSavedToGallery(id: Long, saved: Boolean)

    @Query("UPDATE contents SET savedToDownloads = :saved WHERE id = :id")
    suspend fun setSavedToDownloads(id: Long, saved: Boolean)

    // v1.1.36 (richiesta di Ale): cancellazione di FILE SINGOLI dentro un post
    @Query("UPDATE contents SET localPaths = :paths WHERE id = :id")
    suspend fun updateLocalPaths(id: Long, paths: List<String>)

    @Query("DELETE FROM contents WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM contents")
    suspend fun clearAll()

    // v1.1.18: categorie/tag
    @Query("UPDATE contents SET categories = :categories WHERE id = :id")
    suspend fun updateCategories(id: Long, categories: List<String>)

    @Query("SELECT * FROM categories ORDER BY name COLLATE NOCASE")
    fun observeCategories(): Flow<List<CategoryEntity>>

    // v1.1.35 (backup completo): tutte le categorie in una lettura, per l'export
    @Query("SELECT * FROM categories")
    suspend fun getAllCategoriesOnce(): List<CategoryEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCategory(category: CategoryEntity)

    @Query("DELETE FROM categories WHERE name = :name")
    suspend fun deleteCategory(name: String)
}
