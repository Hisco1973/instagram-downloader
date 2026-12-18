# TODO — prossime modifiche richieste

Da implementare alla prossima richiesta di modifica (NON ancora sviluppate):

1. **Pulsante elimina su ogni riquadro dei download recenti**
   - Elimina il post con tutti i file dalla memoria, con dialog di conferma prima della cancellazione.

2. **Selezione multipla con long-press**
   - Tenendo premuto su un riquadro scaricato si attiva la modalità selezione; tap sugli altri riquadri li seleziona/evidenzia.
   - In alto compare un pulsante col cestino che elimina in un colpo solo tutti i post selezionati (con conferma).

3. **Aggiornamento in-app senza disinstallare**
   - Quando esce una nuova versione (APK dalla Release GitHub), l'app la rileva all'apertura.
   - Pulsante "Aggiorna": scarica l'APK e lancia l'installazione in-place (PackageInstaller / intent ACTION_INSTALL_PACKAGE), mantenendo dati e sessioni — niente più disinstallare/reinstallare.
   - Nota tecnica: l'aggiornamento diretto funziona solo se l'APK è firmato con la stessa chiave della versione installata (la CI firma con la chiave debug, quindi va mantenuta coerente).

## Roadmap facoltativa

- Verificare periodicamente gli endpoint dei social (Instagram/Threads/TikTok cambiano le API) e aggiornare gli estrattori in `app/src/main/java/com/socialgrab/app/extract/`.
