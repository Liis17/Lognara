package com.lognara.client.ui.screens.data

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.LognaraApi

/**
 * Повторяет чтение видимого экрана, когда Dock снова отвечает. Эффект живёт вместе с экраном,
 * поэтому Dock проверяет только открытый экран, а остальные обновляются при открытии.
 */
@Composable
fun RefreshWhenDockReturns(
    api: LognaraApi,
    session: DeviceSession,
    awaitsDock: Boolean,
    loading: Boolean,
    onRefresh: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val refresh by rememberUpdatedState(onRefresh)
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle, session, awaitsDock, loading, attempt) {
        if (loading) return@LaunchedEffect
        if (!awaitsDock) {
            attempt = 0
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            api.awaitDock(session, attempt)
            refresh()
            // Перезапускает эффект, даже если обновление завершилось до следующего кадра.
            attempt++
        }
    }
}
