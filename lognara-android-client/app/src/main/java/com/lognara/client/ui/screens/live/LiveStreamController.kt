package com.lognara.client.ui.screens.live

import com.lognara.client.data.ApiException
import com.lognara.client.data.LiveConnection
import com.lognara.client.data.LiveStreamListener
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class LiveStatus { Disconnected, Connecting, Connected, Reconnecting, CoreError }

class LiveStreamController(
    private val scope: CoroutineScope,
    private val openStream: (LiveStreamListener) -> LiveConnection,
    private val checkSession: suspend () -> Unit,
    private val onStatus: (LiveStatus) -> Unit,
    private val onEvent: (String?, String) -> Unit,
    private val waitBeforeRetry: suspend (Long) -> Unit = { delay(it) },
) {
    private var task: Job? = null
    private val generation = AtomicLong()

    fun start() {
        if (task?.isActive == true) return
        val subscription = generation.incrementAndGet()
        task = scope.launch { reconnectLoop(subscription) }
    }

    fun stop() {
        generation.incrementAndGet()
        task?.cancel()
        task = null
        onStatus(LiveStatus.Disconnected)
    }

    private suspend fun reconnectLoop(subscription: Long) {
        var backoffMs = 1_000L
        try {
            while (currentCoroutineContext().isActive) {
                currentCoroutineContext().ensureActive()
                onStatus(LiveStatus.Connecting)
                val ended = CompletableDeferred<Int?>()
                val retryDelay = AtomicLong(backoffMs)
                var openedConnection: LiveConnection? = null
                val endCode = try {
                    openedConnection = openStream(
                        LiveStreamListener(
                            onOpen = {
                                if (generation.get() == subscription && !ended.isCompleted) {
                                    retryDelay.set(1_000L)
                                    onStatus(LiveStatus.Connected)
                                }
                            },
                            onEvent = { type, data ->
                                if (generation.get() == subscription && !ended.isCompleted) onEvent(type, data)
                            },
                            onClosed = { ended.complete(null) },
                            onFailure = { status -> ended.complete(status) },
                        ),
                    )
                    ended.await()
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Exception) {
                    null
                } finally {
                    ended.cancel()
                    openedConnection?.cancel()
                }

                if (endCode == 401) break
                try {
                    checkSession()
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: ApiException.Unauthorized) {
                    break
                } catch (_: Exception) {
                    // Любой ответ кроме 401 разрешает повторить подключение.
                }
                if (!currentCoroutineContext().isActive) break
                backoffMs = retryDelay.get()
                onStatus(LiveStatus.Reconnecting)
                waitBeforeRetry(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        } finally {
            if (generation.get() == subscription) onStatus(LiveStatus.Disconnected)
        }
    }
}
