package com.socialgrab.app.net

/**
 * v1.1.71 (richiesta di Ale: "controlla sessione... mi dice se e' ancora
 * loggato a tutti gli effetti o se c'e' qualcosa che non va"):
 * risultato del controllo VERO della sessione, chiesto al SERVER (non
 * guardando solo se i cookie esistono ancora nel telefono).
 */
sealed class SessionCheck {

    /** Il server riconosce i cookie: la sessione vale a tutti gli effetti. */
    data class Alive(val detail: String) : SessionCheck()

    /** Il server rifiuta i cookie: sessione scaduta o invalidata, serve login. */
    data class Dead(val detail: String) : SessionCheck()

    /** Non riesco a dire (rete giu', rate limit, risposta inattesa). */
    data class Unknown(val detail: String) : SessionCheck()
}
