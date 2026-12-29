package com.socialgrab.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class Platform { INSTAGRAM, THREADS, TIKTOK, UNKNOWN }

// FIX v1.1.31: HIGHLIGHT = storie in evidenza (link /s/ o /stories/highlights/)
enum class ContentType { PHOTO, VIDEO, CAROUSEL, STORY, HIGHLIGHT, ALBUM, PROFILE, UNKNOWN }

enum class ContentStatus { QUEUED, EXTRACTING, DOWNLOADING, SAVED_LOCALLY, ERROR }

@Entity(tableName = "contents")
data class ContentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val originalUrl: String,
    val platform: Platform,
    val contentType: ContentType,
    val status: ContentStatus,
    val caption: String = "",
    val author: String = "",
    val postedAt: String = "",
    val likes: Long = 0,
    val localPaths: List<String> = emptyList(),
    val thumbnailPath: String? = null,
    val savedToGallery: Boolean = false,
    val savedToDownloads: Boolean = false,
    val viaExternal: Boolean = false,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** v1.1.18: categorie/tag assegnati da Ale (es. "Sfondi 4K", "Meme") */
    val categories: List<String> = emptyList(),
    /**
     * v1.1.32 (richiesta di Ale: "voglio sapere con quale metodo hai
     * scaricato qualcosa"): metodo che HA funzionato. "nativo" = estrazione
     * diretta dell'app; "sito: <host>" = sito di download di fallback.
     */
    val method: String = "",
    /** v1.1.32: metodi provati e falliti prima di quello buono */
    val failedMethods: List<String> = emptyList(),
    /**
     * v1.1.73 (richiesta di Ale): elementi del profilo NON scaricati dal
     * grabber ("url|motivo"), per il resoconto e il "Riprova i falliti".
     */
    val failedItems: List<String> = emptyList(),
    /**
     * v1.1.74 (richiesta di Ale): true = per scaricare questo post e' stato
     * usato l'ACCOUNT di Ale (cookie di login); false = tutto anonimo o
     * via siti di terze parti. Visibile nel dettaglio del post.
     */
    val accountUsed: Boolean = false
)
