package com.socialgrab.app.ui.home

import com.socialgrab.app.data.ContentEntity
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * v1.1.74 (richiesta di Ale): risultato della scansione profilo pronto per
 * la domanda "scaricare tutto?". Vive in un StateFlow (non piu' nell'evento
 * SharedFlow della Home, che si PERDEVA quando la tab Home non era composta:
 * Ale in Impostazioni non vedeva mai il dialog). Lo raccoglie MainActivity,
 * che e' composta SEMPRE: dialog sopra qualsiasi schermata se l'app e' aperta,
 * notifica se l'app e' in background.
 */
data class ProfileAsk(
    val scan: com.socialgrab.app.extract.ProfileScan,
    val url: String,
    // v1.2.21: se il dialog nasce da Riprova/Controlla aggiornamenti su un
    // riquadro PROFILO gia' in archivio, qui c'e' l'id di quel record: il
    // bottone diventa "Si', aggiorna" e aggiorna QUEL riquadro invece di
    // crearne uno nuovo.
    val recordId: Long? = null
)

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

    /**
     * v1.1.74: la scansione profilo e' finita e aspetta la risposta di Ale.
     * StateFlow: l'evento NON si perde anche se nessuna schermata sta
     * ascoltando in questo momento.
     */
    val profileAsk = MutableStateFlow<ProfileAsk?>(null)

    fun requestProfileAsk(scan: com.socialgrab.app.extract.ProfileScan, url: String, recordId: Long? = null) {
        profileAsk.value = ProfileAsk(scan, url, recordId)
    }

    fun consumedProfileAsk() {
        profileAsk.value = null
    }

    fun consumedGoHome() {
        goHome.value = null
    }

    fun consumedRecordId() {
        pendingRecordId.value = null
    }
}
