package com.socialgrab.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * v1.1.18: categoria creata da Ale dentro l'app (es. "Sfondi 4K").
 * Una categoria puo' esistere anche senza contenuti assegnati.
 * Un contenuto puo' stare in PIU' categorie insieme (tag): la lista
 * sta in ContentEntity.categories.
 */
@Entity(tableName = "categories")
data class CategoryEntity(
    @PrimaryKey val name: String,
    val createdAt: Long = System.currentTimeMillis()
)
