package com.socialgrab.app.ui.home

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Bus dei link in arrivo da condivisione (ACTION_SEND) o deep link
 * (ACTION_VIEW): visibile da qualsiasi schermata dell'app.
 * - [incoming]: link appena ricevuto, in attesa della conferma dell'utente
 * - [accepted]: link confermato dal popup, da inserire nella casella di testo
 */
object SharedLinkBus {
    val incoming = MutableStateFlow<String?>(null)
    val accepted = MutableStateFlow<String?>(null)
}
