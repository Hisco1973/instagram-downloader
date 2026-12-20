package com.socialgrab.app.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

class SettingsViewModel : ViewModel() {

    private val app = SocialGrabApp.get()
    private val session = InstagramSession.get(app)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val themeMode = MutableStateFlow(
        prefs.getString("theme", ThemeMode.SCURO.name)?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
            ?: ThemeMode.SCURO
    )

    val loggedIn = MutableStateFlow(session.isLoggedIn())
    val username = MutableStateFlow(session.username())

    // FIX v1.1.23: istanza personalizzata del servizio esterno (cobalt):
    // le istanze pubbliche cambiano spesso, cosi' Ale puo' aggiornarla da solo
    val cobaltInstance = MutableStateFlow(prefs.getString("cobalt_instance", "").orEmpty())

    fun setCobaltInstance(url: String) {
        val clean = url.trim()
        cobaltInstance.value = clean
        prefs.edit().putString("cobalt_instance", clean).apply()
        viewModelScope.launch {
            _events.emit(if (clean.isBlank()) "Istanza personalizzata rimossa" else "Istanza salvata: verrà usata per prima")
        }
    }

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
     * FIX v1.1.15: rilegge lo stato della sessione. Chiamato da
     * SettingsScreen a ogni ON_RESUME: il login avviene in un'Activity
     * separata e senza questo refresh lo stato restava vecchio.
     */
    fun refreshLogin() {
        loggedIn.value = session.isLoggedIn()
        username.value = session.username()
    }

    fun logout() {
        session.logout()
        loggedIn.value = false
        username.value = null
        viewModelScope.launch { _events.emit("Sessione Instagram terminata") }
    }

    fun clearAllData() {
        viewModelScope.launch(Dispatchers.IO) {
            app.repository.clearAll()
            _events.emit("Dati e archivio cancellati")
        }
    }
}
