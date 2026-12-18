# TODO — prossime modifiche richieste

Completato (versione 1.1.0):

1. **Pulsante elimina su ogni riquadro dei download recenti** — fatto: icona cestino rossa con dialog di conferma.
2. **Selezione multipla con long-press** — fatto: long-press attiva la modalità selezione, i riquadri selezionati si evidenziano con bordo ciano, in alto compaiono contatore e cestino per eliminare tutti i selezionati (con conferma).
3. **Aggiornamento in-app senza disinstallare** — fatto: all'avvio l'app controlla l'ultima Release GitHub; se c'è una versione nuova appare un dialog con pulsante "Aggiorna" che scarica l'APK e avvia l'installazione sopra la versione esistente (i dati restano intatti). Al primo utilizzo Android chiede di abilitare "Installa app sconosciute" per SocialGrab (una volta sola). Pulsante "Controlla aggiornamenti" anche in Impostazioni.
4. **Nome dell'APK di release** — fatto: l'asset della Release si chiama `SocialGrab_v1.x.x.apk`.

## Note per il futuro

- Verificare periodicamente gli endpoint dei social (Instagram/Threads/TikTok cambiano le API) e aggiornare gli estrattori in `app/src/main/java/com/socialgrab/app/extract/`.
- L'aggiornamento in-app richiede che le release successive siano firmate con la stessa chiave della CI (firma debug): non cambiare la configurazione di signing.
