package com.lognara.client.data

import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

private const val NETWORK_SETTLE_MILLIS = 1_000L

/**
 * Появление или смена сети по умолчанию. Доступ в интернет не проверяется: Dock может быть
 * в локальной сети. Callback зарегистрирован, только пока поток собирают.
 */
fun defaultNetworkChanges(connectivity: ConnectivityManager): Flow<Unit> = flow {
    val states = callbackFlow<Network?> {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(network)
            }

            override fun onLost(network: Network) {
                trySend(null)
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                trySend(network.takeUnless { blocked })
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }
    emitAll(networkChanges(connectivity.activeNetwork, states))
}

/** Дребезг в пределах секунды сворачивается в итоговое состояние, потеря сети не сообщается. */
@OptIn(FlowPreview::class)
internal fun <T : Any> networkChanges(initial: T?, states: Flow<T?>): Flow<Unit> = flow {
    var current = initial
    states.debounce(NETWORK_SETTLE_MILLIS).collect { state ->
        if (state != null && state != current) emit(Unit)
        current = state
    }
}
