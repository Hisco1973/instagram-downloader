package com.socialgrab.app.ui.home

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Bus dei link in arrivo da condivisione (ACTION_SEND) o deep link
 * (ACTION_VIEW): visibile da qualsiasi schermata dell'app.
 * - [incoming]: link appena ricevuto, in attesa della conferma dell'utente
 * - [accepted]: link confermato dal popup, da inserire nella casella di testo
 */
object SharedLinkBus {
    val incoming = MutableStateFlow<String?>(null)
    val accepted = MutableStateFlow<String?>(null)

    /**
     * v1.1.41 (richiesta di Ale: "quando metto a scaricare qualcosa, in
     * qualsiasi parte dell'app sono, deve focussarsi sul nuovo post cosi'
     * che vedo che e' partito"): contatore che scatta a ogni NUOVO download
     * avviato (casella, condivisione, deep link). La Home lo ascolta e
     * scrolla in cima alla lista. Vive nel bus perche' il download puo'
     * partire anche da MainActivity mentre la Home non e' ancora composta.
     */
    private val _focusNewDownload = MutableStateFlow(0)
    val focusNewDownload: StateFlow<Int> = _focusNewDownload

    /** v1.1.41: segnala alla Home un nuovo download appena partito */
    fun requestFocusOnNewDownload() {
        _focusNewDownload.value = _focusNewDownload.value + 1
    }
}
