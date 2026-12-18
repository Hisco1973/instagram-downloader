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

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events

    fun setTheme(mode: ThemeMode) {
        themeMode.value = mode
        prefs.edit().putString("theme", mode.name).apply()
    }

    fun login(user: String, password: String, twoFactor: String?, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = session.login(user, password, twoFactor)
            when (result) {
                is InstagramSession.LoginResult.Success -> {
                    loggedIn.value = true
                    username.value = session.username()
                    _events.emit("Accesso a Instagram riuscito")
                    onResult(true, "successo")
                }
                InstagramSession.LoginResult.NeedTwoFactor ->
                    onResult(false, "2fa")
                is InstagramSession.LoginResult.Error -> {
                    _events.emit("Accesso non riuscito")
                    onResult(false, "errore")
                }
            }
        }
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
