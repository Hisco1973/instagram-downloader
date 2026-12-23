package com.socialgrab.app.ui.home

import com.socialgrab.app.data.ContentEntity
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * FIX v1.1.45 (richiesta di Ale): un tap su un post della Home apre il
 * dettaglio dello stesso post in Cronologia. Il bus porta l'entity dalla
 * Home (che la ha gia' in mano) alla HistoryScreen (che potrebbe non
 * essere ancora composta): MainActivity ascolta e scrolla sulla tab
 * Cronologia, HistoryScreen ascolta e apre il DetailDialog.
 */
object ContentFocusBus {

    val open = MutableStateFlow<ContentEntity?>(null)

    fun requestOpen(content: ContentEntity) {
        open.value = content
    }

    fun consumed() {
        open.value = null
    }
}
