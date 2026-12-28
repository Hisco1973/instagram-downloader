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

    /**
     * v1.1.62 (richiesta di Ale): tap su una notifica di download =
     * app aperta in Home col focus sul post di quella notifica. Dalla
     * notifica si ha solo l'ID del record: lo scroll e l'evidenziazione
     * li fa HomeScreen, che ha la lista dei recenti.
     */
    val pendingRecordId = MutableStateFlow<Long?>(null)

    /**
     * v1.1.73 (richiesta di Ale: "quando clicco sulla notifica deve aprirsi
     * l'app SEMPRE, non solo se sono gia' in Home"): segnale per SocialGrabApp,
     * che chiude la Cronologia se aperta e torna alla tab Home. Vive separato
     * da pendingRecordId perche' il consumatore e' diverso: niente gara con
     * HomeScreen, che consuma l'altro.
     */
    val goHome = MutableStateFlow<Long?>(null)

    fun requestRecordFocus(id: Long) {
        pendingRecordId.value = id
        goHome.value = id
    }

    fun consumedGoHome() {
        goHome.value = null
    }

    fun consumedRecordId() {
        pendingRecordId.value = null
    }
}
