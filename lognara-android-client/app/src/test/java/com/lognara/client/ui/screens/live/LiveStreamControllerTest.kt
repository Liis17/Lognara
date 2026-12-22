package com.lognara.client.ui.screens.live

import com.lognara.client.data.LiveConnection
import com.lognara.client.data.LiveStreamListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStreamControllerTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun callbacksFromStoppedStreamDoNotAffectNewConnection() = runTest {
        val listeners = mutableListOf<LiveStreamListener>()
        val received = mutableListOf<String>()
        var status = LiveStatus.Disconnected
        val controller = LiveStreamController(
            scope = this,
            openStream = { listener ->
                listeners += listener
                LiveConnection { }
            },
            checkSession = { },
            onStatus = { status = it },
            onEvent = { _, data -> received += data },
        )

        controller.start()
        testScheduler.runCurrent()
        controller.stop()
        controller.start()
        testScheduler.runCurrent()
        val (old, current) = listeners

        old.onOpen()
        old.onEvent("logs", "stale")
        assertEquals(LiveStatus.Connecting, status)
        assertEquals(emptyList<String>(), received)

        current.onOpen()
        current.onEvent("logs", "fresh")
        assertEquals(LiveStatus.Connected, status)
        assertEquals(listOf("fresh"), received)
        controller.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stoppingDuringBackoffPreventsAnotherConnection() = runTest {
        var connections = 0
        var sessionChecks = 0
        val retryDelay = mutableListOf<Long>()
        val controller = LiveStreamController(
            scope = this,
            openStream = { listener ->
                connections++
                listener.onClosed()
                LiveConnection { }
            },
            checkSession = { sessionChecks++ },
            onStatus = { },
            onEvent = { _, _ -> },
            waitBeforeRetry = { milliseconds ->
                retryDelay += milliseconds
                delay(milliseconds)
            },
        )

        controller.start()
        testScheduler.runCurrent()
        assertEquals(1, connections)
        assertEquals(1, sessionChecks)
        assertEquals(listOf(1_000L), retryDelay)

        controller.stop()
        testScheduler.advanceTimeBy(60_000L)
        testScheduler.runCurrent()

        assertEquals(1, connections)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun networkChangeSkipsBackoffAndReplacesOpenStream() = runTest {
        val listeners = mutableListOf<LiveStreamListener>()
        val controller = LiveStreamController(
            scope = this,
            openStream = { listener ->
                listeners += listener
                LiveConnection { }
            },
            checkSession = { },
            onStatus = { },
            onEvent = { _, _ -> },
        )
        controller.reconnectNow()
        controller.start()
        testScheduler.runCurrent()
        listeners.last().onFailure(null)
        testScheduler.runCurrent()
        assertEquals("ожидание backoff", 1, listeners.size)

        controller.reconnectNow()
        testScheduler.runCurrent()
        assertEquals(2, listeners.size)

        listeners.last().onOpen()
        controller.reconnectNow()
        testScheduler.runCurrent()
        assertEquals("открытый поток заменён один раз", 3, listeners.size)

        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(3, listeners.size)
        controller.stop()
    }
}
