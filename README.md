# SocialGrab

**SocialGrab** è un downloader nativo Android per contenuti social: incolli (o condividi da qualsiasi app) un link di un post, reel o storia **Instagram**, un post di **Threads** o un video **TikTok**, e l'app scarica **tutto il contenuto** — foto, video, didascalia e metadata — in formato originale (nessuna ricompressione), prima in archivio locale e poi, quando vuoi, in Galleria o nella cartella Download. Il funzionamento ricorda i bot Telegram di download, ma come app nativa moderna in Jetpack Compose, tema scuro e UI interamente in italiano.

## Caratteristiche

- **Zero intermediari**: l'estrazione avviene on-device parlando direttamente con i server dei social, con header e User-Agent realistici (modalità stealth).
- **Tutti i media del contenuto**: caroselli completi, album TikTok foto-mode, video in qualità massima (playAddr), didascalia, autore, data, like, URL originale.
- **Archivio locale permanente**: ogni contenuto resta nello storage privato dell'app finché non lo salvi (o elimini).
- **Salvataggio in Galleria / Download** tramite MediaStore, con nome file parlante (`piattaforma_autore_data.ext`) e gestione duplicati (sovrascrivi/salta).
- **Cronologia** persistente con ricerca e filtri per piattaforma e tipo.
- **Login Instagram** (con supporto 2FA) per storie e contenuti che lo richiedono; sessione salvata cifrata (EncryptedSharedPreferences) e riusata senza re-login.
- **Fallback esterno (cobalt.tools)** attivato **solo** dopo conferma esplicita in dialog; i contenuti scaricati così sono marcati in cronologia.
- **Background + notifiche**: download con WorkManager, coda che riparte quando torna la rete, notifiche di progresso.
- **Anti-ban**: rate limiting per dominio (max 12 richieste/minuto), delay pseudo-casuali 1–4 s tra richieste, backoff esponenziale con jitter su 429/403, header coerenti di sessione.

## Stack

Kotlin · Jetpack Compose + Material 3 · MVVM (Repository + Flow) · Room · WorkManager · OkHttp (client stealth custom) · Coil · EncryptedSharedPreferences · MediaStore · minSdk 26, targetSdk 34.

## Compilazione

### Android Studio
1. Clona la repo e apri la cartella in Android Studio (Hedgehog o successivo, JDK 17).
2. Lascia sincronizzare Gradle (il wrapper scarica Gradle 8.7 automaticamente).
3. `Build > Build App(s) / Build APK(s)` per generare l'APK debug, oppure genera un APK firmato da `Build > Generate Signed App Bundle / APK`.

### Da terminale
```bash
./gradlew assembleDebug
# APK in app/build/outputs/apk/debug/app-debug.apk
```

### APK già pronto (GitHub Actions)
- A ogni push su `main` la CI compila l'APK debug e lo pubblica come **artifact** nella pagina *Actions* della repo.
- Alla creazione di un tag `v*` (es. `v1.0.0`) la CI compila l'APK release (firma debug, adatto a uso personale) e lo pubblica come asset nella sezione **Releases**.

```bash
git tag v1.0.0 && git push origin v1.0.0
```

## Come si usa

1. **Incolla** un link nell'apposita casella della Home (o usa "Condividi → SocialGrab" da Instagram/Threads/TikTok): l'app riconosce piattaforma e tipo contenuto, poi premi **Scarica**.
2. Il contenuto finisce in **archivio locale** e compare tra i "Download recenti": da lì puoi salvarlo in **Galleria** o **Download** in ogni momento, riaprire il link, o eliminarlo.
3. Se il download diretto fallisce, appare una dialog: il fallback esterno (cobalt.tools) parte **solo** se confermi esplicitamente.
4. Nelle **Impostazioni**: login Instagram (per storie e contenuti privati a cui hai accesso), tema chiaro/scuro/sistema, cancellazione dati.

## Note tecniche e manutenzione

I social cambiano spesso le proprie API interne. L'architettura è isolata per piattaforma (`app/src/main/java/com/socialgrab/app/extract/`) e ogni estrattore è sostituibile in modo indipendente:

- **Instagram** (`InstagramExtractor`): GraphQL web + pagina embed con parsing del JSON incorporato; storie via sessione di login. Se Instagram modifica `query_hash`, i formati di login (`enc_password`) o l'app ID (`936619743392459`), va aggiornato solo quel file.
- **Threads** (`ThreadsExtractor`): parsing del JSON incorporato nella pagina pubblica del post del client web.
- **TikTok** (`TikTokExtractor`): risoluzione link corti (`vm.`/`vt.tiktok.com`) + parsing di `playAddr`/`imagePost` dalla pagina.
- **cobalt.tools** (`CobaltClient`): l'endpoint pubblico può cambiare o richiedere una propria API key in futuro; in tal caso aggiornare solo quel client.

Eventuali malfunzionamenti di un estrattore si manifestano come errore pulito in cronologia (con messaggio specifico) e la dialog di fallback — mai come crash.

## Aggiornamenti in-app

L'app controlla automaticamente la Release più recente su GitHub all'avvio (e da **Impostazioni → Aggiornamenti → Controlla aggiornamenti**). Se c'è una nuova versione compare un dialog: premi **Aggiorna** e l'APK viene scaricato e installato *sopra* la versione esistente, **senza disinstallare nulla** — cronologia, archivio e sessione Instagram restano intatti.

Al primo aggiornamento Android chiede una volta sola di abilitare *"Installa app sconosciute"* per SocialGrab (serve perché l'APK non arriva dal Play Store). Nota: l'aggiornamento diretto funziona finché gli APK sono firmati con la stessa chiave della CI (firma debug) — non cambiare la configurazione di signing.

## Permessi

- `INTERNET`, `ACCESS_NETWORK_STATE`: rete.
- `REQUEST_INSTALL_PACKAGES`: per l'aggiornamento in-app (chiesto con conferma di sistema, una volta sola).
- `POST_NOTIFICATIONS` (Android 13+): notifiche di download, richiesto a runtime con spiegazione.
- `WRITE_EXTERNAL_STORAGE` **solo** su Android 8–9 e solo al momento del primo salvataggio in galleria/Download; da Android 10 in poi si usa MediaStore senza permessi di storage.

## Struttura del progetto

```
app/src/main/java/com/socialgrab/app/
├── SocialGrabApp.kt        # Application, canali notifiche
├── MainActivity.kt        # NAV + intent (share/deep link)
├── data/                  # Room: cronologia, repository
├── net/                   # StealthHttpClient, rate limiter, sessione IG cifrata
├── extract/               # Estrattori per piattaforma + fallback cobalt
├── download/              # Download streaming con progresso
├── save/                  # MediaStore (Galleria/Download/metadata)
├── work/                  # WorkManager: coda e worker
└── ui/                    # Compose: Home, Cronologia, Impostazioni
```

## Licenza

Uso personale. Scarica solo contenuti cui hai diritto di accesso; rispetta i termini di servizio delle piattaforme.
