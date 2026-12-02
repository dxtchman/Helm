@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.andy.helm.ui.AppsScreen
import com.andy.helm.ui.Bad
import com.andy.helm.ui.Bg
import com.andy.helm.ui.ControlScreen
import com.andy.helm.ui.Dot
import com.andy.helm.ui.Good
import com.andy.helm.ui.HelmTheme
import com.andy.helm.ui.MediaScreen
import com.andy.helm.ui.Muted
import com.andy.helm.ui.ScreenTab
import com.andy.helm.ui.SettingsScreen
import com.andy.helm.ui.SystemScreen
import com.andy.helm.ui.Ui
import com.andy.helm.ui.Warn
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_SCREEN = 1
        const val TAB_MEDIA = 2
        const val TAB_SYSTEM = 4

        /** Tab a widget asked for; read once by the UI. */
        val requestedTab = mutableIntStateOf(-1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(applicationContext)
        if (savedInstanceState == null) takeTab(intent)
        enableEdgeToEdge()
        setContent { HelmTheme { HelmApp() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeTab(intent)
    }

    private fun takeTab(i: Intent?) {
        val t = i?.getIntExtra(EXTRA_TAB, -1) ?: -1
        if (t >= 0) requestedTab.intValue = t
    }

    override fun onStart() {
        super.onStart()
        Helm.connect()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            Helm.disconnect()
            HelmWidget.refreshAll(applicationContext)
        }
    }

    @Composable
    private fun HelmApp() {
        var tab by remember { mutableIntStateOf(0) }
        var settings by remember { mutableStateOf(!Prefs.paired) }
        val conn by Helm.state.collectAsState()
        val snack = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val toast: (String) -> Unit = { msg -> scope.launch { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(msg) } }

        LaunchedEffect(Unit) { Helm.events.collect { toast(it) } }
        LaunchedEffect(Prefs.keepAwake) {
            if (Prefs.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        // On the Screen tab, landscape always goes edge to edge so the PC screen gets the full height
        val full = (Ui.fullscreen || landscape) && tab == 1 && !settings
        LaunchedEffect(full) {
            val c = WindowCompat.getInsetsController(window, window.decorView)
            if (full) {
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                c.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        val wanted by MainActivity.requestedTab
        LaunchedEffect(wanted) {
            if (wanted >= 0) {
                tab = wanted
                if (Prefs.paired) settings = false
                MainActivity.requestedTab.intValue = -1
            }
        }
        BackHandler(settings && Prefs.paired) { settings = false }
        BackHandler(full) { if (Ui.fullscreen) Ui.fullscreen = false else tab = 0 }

        Scaffold(
            containerColor = Bg,
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                if (!full) TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Bg),
                    navigationIcon = {
                        if (settings && Prefs.paired) IconButton(onClick = { settings = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                        }
                    },
                    title = {
                        if (settings) Text("Settings") else Column {
                            Text(Prefs.pcName.ifBlank { "Helm" }, fontSize = 18.sp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Dot(when (conn.status) {
                                    Status.Connected -> Good
                                    Status.Connecting -> Warn
                                    else -> Bad
                                })
                                Text(
                                    when (conn.status) {
                                        Status.Connected -> "Connected · ${conn.via}"
                                        else -> conn.message.ifBlank { "Not connected" }
                                    },
                                    fontSize = 12.sp, color = Muted, maxLines = 1
                                )
                            }
                        }
                    },
                    actions = {
                        if (!settings) {
                            if (conn.status == Status.Offline || conn.status == Status.Idle) {
                                TextButton(onClick = { Helm.reconnect() }) { Text("Retry") }
                            }
                            IconButton(onClick = { settings = true }) { Icon(Icons.Filled.Settings, "Settings") }
                        }
                    }
                )
            },
            bottomBar = {
                if (!settings && !full) NavigationBar(containerColor = Bg) {
                    val items = listOf(
                        Icons.Filled.Mouse to "Control", Icons.Filled.DesktopWindows to "Screen",
                        Icons.Filled.MusicNote to "Media", Icons.Filled.Apps to "Apps", Icons.Filled.Memory to "System"
                    )
                    items.forEachIndexed { i, (icon, label) ->
                        NavigationBarItem(tab == i, { tab = i }, icon = { Icon(icon, label) }, label = { Text(label) })
                    }
                }
            }
        ) { pad ->
            val used = if (full) PaddingValues(0.dp) else pad
            Box(Modifier.fillMaxSize().padding(used).consumeWindowInsets(used)) {
                if (settings) {
                    SettingsScreen(toast)
                } else when (tab) {
                    0 -> ControlScreen()
                    1 -> ScreenTab()
                    2 -> MediaScreen()
                    3 -> AppsScreen()
                    else -> SystemScreen(toast)
                }
            }
        }
    }
}
