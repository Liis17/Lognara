package com.lognara.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import android.graphics.Color
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lognara.client.ui.AppViewModel
import com.lognara.client.ui.AppNavigation
import com.lognara.client.ui.screens.data.LocalDockUnreachable
import com.lognara.client.ui.theme.LognaraTheme

class MainActivity : ComponentActivity() {
    private val appViewModel by viewModels<AppViewModel> {
        val container = (application as LognaraApplication).container
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(container) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Тема только тёмная: светлые значки системных панелей независимо от режима системы.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            LognaraTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val session by appViewModel.session.collectAsStateWithLifecycle()
                    val unreachableSession by appViewModel.container.api.unreachableSession.collectAsStateWithLifecycle()
                    val offline = session != null && session == unreachableSession
                    Column(if (offline) Modifier.fillMaxSize().statusBarsPadding() else Modifier.fillMaxSize()) {
                        if (offline) {
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(
                                    text = stringResource(R.string.dock_offline),
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            CompositionLocalProvider(LocalDockUnreachable provides offline) {
                                AppNavigation(appViewModel)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as LognaraApplication).container.updater.onAppResumed()
    }

    override fun onPause() {
        (application as LognaraApplication).container.updater.onAppPaused()
        super.onPause()
    }
}
