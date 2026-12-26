package com.socialgrab.app.ui.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.backup.BackupManager
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.ThreadsSession
import com.socialgrab.app.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

class SettingsViewModel : ViewModel() {

    private val app = SocialGrabApp.get()
    private val session = InstagramSession.get(app)
    private val threadsSession = ThreadsSession.get(app)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val themeMode = MutableStateFlow(
        prefs.getString("theme", ThemeMode.SCURO.name)?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
            ?: ThemeMode.SCURO
    )

    val loggedIn = MutableStateFlow(session.isLoggedIn())
    val username = MutableStateFlow(session.username())

    /**
     * v1.1.35: login Threads separato (l'account e' quello Instagram ma i
     * cookie di sessione vivono sul dominio threads.com, dal v1.1.69).
     */
    val threadsLoggedIn = MutableStateFlow(threadsSession.isLoggedIn())

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events

    fun setTheme(mode: ThemeMode) {
        themeMode.value = mode
        prefs.edit().putString("theme", mode.name).apply()
    }

    fun onWebLoginSuccess() {
        loggedIn.value = true
        username.value = session.username()
        viewModelScope.launch { _events.emit("Accesso a Instagram riuscito") }
    }

    /**
     * FIX v1.1.15: rilegge lo stato delle sessioni. Chiamato da
     * SettingsScreen a ogni ON_RESUME: i login avvengono in Activity
     * separate e senza questo refresh lo stato restava vecchio.
     */
    fun refreshLogin() {
        loggedIn.value = session.isLoggedIn()
        username.value = session.username()
        threadsLoggedIn.value = threadsSession.isLoggedIn()
    }

    // ---------- v1.1.71 (richiesta di Ale): Controlla sessione ----------

    /** Risultato del controllo VERO della sessione, chiesto al server. */
    sealed class SessionCheckUi {
        object Checking : SessionCheckUi()
        data class Done(val alive: Boolean?, val message: String) : SessionCheckUi()
    }

    val igSessionCheck = MutableStateFlow<SessionCheckUi?>(null)
    val threadsSessionCheck = MutableStateFlow<SessionCheckUi?>(null)

    fun checkIgSession() {
        if (igSessionCheck.value is SessionCheckUi.Checking) return
        igSessionCheck.value = SessionCheckUi.Checking
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { session.checkAlive() }.getOrNull()
            igSessionCheck.value = when (result) {
                is com.socialgrab.app.net.SessionCheck.Alive -> SessionCheckUi.Done(true, result.detail)
                is com.socialgrab.app.net.SessionCheck.Dead -> SessionCheckUi.Done(false, result.detail)
                is com.socialgrab.app.net.SessionCheck.Unknown -> SessionCheckUi.Done(null, result.detail)
                null -> SessionCheckUi.Done(null, "Controllo non riuscito: riprova tra poco.")
            }
        }
    }

    fun checkThreadsSession() {
        if (threadsSessionCheck.value is SessionCheckUi.Checking) return
        threadsSessionCheck.value = SessionCheckUi.Checking
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { threadsSession.checkAlive() }.getOrNull()
            threadsSessionCheck.value = when (result) {
                is com.socialgrab.app.net.SessionCheck.Alive -> SessionCheckUi.Done(true, result.detail)
                is com.socialgrab.app.net.SessionCheck.Dead -> SessionCheckUi.Done(false, result.detail)
                is com.socialgrab.app.net.SessionCheck.Unknown -> SessionCheckUi.Done(null, result.detail)
                null -> SessionCheckUi.Done(null, "Controllo non riuscito: riprova tra poco.")
            }
        }
    }

    fun dismissIgSessionCheck() { igSessionCheck.value = null }

    fun dismissThreadsSessionCheck() { threadsSessionCheck.value = null }

    fun logout() {
        session.logout()
        loggedIn.value = false
        username.value = null
        viewModelScope.launch { _events.emit("Sessione Instagram terminata") }
    }

    /** v1.1.35: disconnette SOLO la sessione Threads. */
    fun logoutThreads() {
        threadsSession.logout()
        threadsLoggedIn.value = false
        viewModelScope.launch { _events.emit("Sessione Threads terminata") }
    }

    fun clearAllData() {
        viewModelScope.launch(Dispatchers.IO) {
            app.repository.clearAll()
            _events.emit("Dati e archivio cancellati")
        }
    }

    // ---------- v1.1.35: backup completo (.sgbackup) ----------

    sealed class BackupState {
        object Idle : BackupState()
        object Working : BackupState()
        data class Duplicates(
            val total: Int,
            val index: Int,
            val author: String,
            val caption: String,
            val url: String
        ) : BackupState()
    }

    val backupState = MutableStateFlow<BackupState>(BackupState.Idle)
    private var pendingImportUri: Uri? = null
    private var pendingParsed: BackupManager.ParsedBackup? = null
    private var pendingDuplicates: List<BackupManager.BackupPost> = emptyList()
    private var duplicateIndex = 0
    private val duplicateDecisions = mutableMapOf<String, Boolean>()

    fun exportBackup(uri: Uri) {
        backupState.value = BackupState.Working
        viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                BackupManager.export(app, uri)
            } catch (e: Exception) {
                "Export non riuscito: " + (e.message ?: e.javaClass.simpleName)
            }
            backupState.value = BackupState.Idle
            _events.emit(message)
        }
    }

    fun importBackup(uri: Uri) {
        backupState.value = BackupState.Working
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val parsed = BackupManager.parse(app, uri)
                val duplicates = BackupManager.findDuplicates(app, parsed)
                if (duplicates.isEmpty()) {
                    val message = BackupManager.apply(app, uri, parsed, emptyMap())
                    backupState.value = BackupState.Idle
                    _events.emit(message)
                } else {
                    pendingImportUri = uri
                    pendingParsed = parsed
                    pendingDuplicates = duplicates
                    duplicateIndex = 0
                    duplicateDecisions.clear()
                    backupState.value = duplicatesState()
                }
            } catch (e: BackupManager.BackupException) {
                backupState.value = BackupState.Idle
                _events.emit("Import annullato: " + (e.message ?: "file non valido"))
            } catch (e: Exception) {
                backupState.value = BackupState.Idle
                _events.emit("Import non riuscito: " + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun duplicatesState(): BackupState {
        val d = pendingDuplicates[duplicateIndex]
        return BackupState.Duplicates(
            pendingDuplicates.size, duplicateIndex, d.author, d.caption, d.originalUrl
        )
    }

    fun decideDuplicate(overwrite: Boolean) {
        val d = pendingDuplicates.getOrNull(duplicateIndex) ?: return
        duplicateDecisions[d.originalUrl] = overwrite
        duplicateIndex++
        if (duplicateIndex >= pendingDuplicates.size) {
            applyImport()
        } else {
            backupState.value = duplicatesState()
        }
    }

    fun decideAll(overwrite: Boolean) {
        while (duplicateIndex < pendingDuplicates.size) {
            duplicateDecisions[pendingDuplicates[duplicateIndex].originalUrl] = overwrite
            duplicateIndex++
        }
        applyImport()
    }

    fun cancelImport() {
        pendingImportUri = null
        pendingParsed = null
        pendingDuplicates = emptyList()
        duplicateIndex = 0
        duplicateDecisions.clear()
        backupState.value = BackupState.Idle
    }

    private fun applyImport() {
        val uri = pendingImportUri
        val parsed = pendingParsed
        if (uri == null || parsed == null) {
            backupState.value = BackupState.Idle
            return
        }
        backupState.value = BackupState.Working
        viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                BackupManager.apply(app, uri, parsed, duplicateDecisions)
            } catch (e: Exception) {
                "Import non riuscito: " + (e.message ?: e.javaClass.simpleName)
            }
            backupState.value = BackupState.Idle
            _events.emit(message)
        }
    }
}
