package com.socialgrab.app

import android.content.Intent
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.update.UpdateBus
import com.socialgrab.app.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.socialgrab.app.extract.LinkParser
import com.socialgrab.app.ui.history.HistoryScreen
import com.socialgrab.app.ui.home.HomeScreen
import com.socialgrab.app.ui.home.SharedLinkBus
import com.socialgrab.app.ui.settings.SettingsScreen
import com.socialgrab.app.ui.theme.SocialGrabTheme
import com.socialgrab.app.ui.theme.ThemeMode

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        val themePref = getSharedPreferences("settings", MODE_PRIVATE)
            .getString("theme", ThemeMode.SCURO.name)
        val startTheme = runCatching { ThemeMode.valueOf(themePref ?: "") }.getOrDefault(ThemeMode.SCURO)
        setContent {
            var themeMode by rememberSaveable { mutableStateOf(startTheme) }
            SocialGrabTheme(themeMode) {
                SocialGrabApp(
                    onThemeChanged = { themeMode = it }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                LinkParser.firstUrlIn(text)?.let { SharedLinkBus.incoming.value = it }
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                SharedLinkBus.incoming.value = uri.toString()
            }
        }
    }
}

data class TabItem(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

@Composable
private fun SocialGrabApp(onThemeChanged: (ThemeMode) -> Unit) {
    val navController = rememberNavController()
    val incomingLink by SharedLinkBus.incoming.collectAsState()
    val updateAvailable by UpdateBus.available.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var updateDownloading by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var updateProgress by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0) }
    val tabs = remember {
        listOf(
            TabItem("home", "Home", Icons.Filled.Download),
            TabItem("cronologia", "Cronologia", Icons.AutoMirrored.Filled.ListAlt),
            TabItem("impostazioni", "Impostazioni", Icons.Filled.Settings)
        )
    }
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = currentRoute == tab.route,
                        onClick = {
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.startDestinationId) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(padding)
        ) {
            composable("home") { HomeScreen(onOpenHistory = { navController.navigate("cronologia") }) }
            composable("cronologia") { HistoryScreen() }
            composable("impostazioni") { SettingsScreen(onThemeChanged = onThemeChanged) }
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        val result = withContext(Dispatchers.IO) { UpdateChecker.check(BuildConfig.VERSION_NAME) }
        if (result is UpdateChecker.CheckResult.Available) {
            UpdateBus.available.value = result.update
        }
    }

    updateAvailable?.let { update ->
        AlertDialog(
            onDismissRequest = { if (!updateDownloading) UpdateBus.available.value = null },
            title = { Text("Nuova versione ${update.version}") },
            text = {
                if (updateDownloading) {
                    Text("Download dell'aggiornamento in corso... $updateProgress%")
                } else {
                    Text(
                        "E' disponibile la versione ${update.version} (hai la ${update.current}).\n" +
                            "Vuoi scaricare e installare l'aggiornamento? I tuoi dati e le sessioni restano intatti."
                    )
                }
            },
            confirmButton = {
                if (!updateDownloading) {
                    TextButton(onClick = {
                        updateDownloading = true
                        scope.launch {
                            val ok = UpdateChecker.downloadAndInstall(context, update.apkUrl) { pct ->
                                updateProgress = pct
                            }
                            updateDownloading = false
                            if (!ok) {
                                android.widget.Toast.makeText(
                                    context,
                                    "Download dell'aggiornamento non riuscito, riprova",
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }) { Text("Aggiorna") }
                }
            },
            dismissButton = {
                if (!updateDownloading) {
                    TextButton(onClick = { UpdateBus.available.value = null }) { Text("Più tardi") }
                }
            }
        )
    }

    incomingLink?.let { url ->
        AlertDialog(
            onDismissRequest = { SharedLinkBus.incoming.value = null },
            title = { Text("Link ricevuto") },
            text = {
                Text(
                    "Hai condiviso un link da un'altra app:\n\n$url\n\nVuoi inserirlo nella casella di testo?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    SharedLinkBus.accepted.value = url
                    SharedLinkBus.incoming.value = null
                }) { Text("Sì") }
            },
            dismissButton = {
                TextButton(onClick = { SharedLinkBus.incoming.value = null }) { Text("No") }
            }
        )
    }
}
