package com.lognara.client.data

import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DockRecoveryTest {
    private val session = DeviceSession("https://dock.lan", "lgd_test", "device-1", "alice")
    private val dockUp = AtomicBoolean(false)
    private val networkUp = AtomicBoolean(true)
    private val requests = AtomicInteger()
    private val changes = MutableSharedFlow<Unit>()

    @Test
    fun flappingNetworkProducesOneChangeAndLossProducesNone() = runTest {
        val states = flow {
            emit("wifi")
            delay(5_000)
            emit(null)
            delay(100)
            emit("cell-1")
            delay(100)
            emit(null)
            delay(100)
            emit("cell-2")
            delay(5_000)
            emit(null)
            delay(200)
            emit("cell-2")
            delay(5_000)
            emit(null)
            delay(5_000)
        }
        assertEquals(1, networkChanges("wifi", states).toList().size)
        assertEquals(1, networkChanges(null, flow { emit("wifi"); delay(2_000) }).toList().size)
    }

    @Test
    fun reachableDockNeedsNoProbe() = runTest {
        api().awaitDock(session, attempt = 0)
        assertEquals(0, requests.get())
    }

    @Test
    fun networkReturnTriggersOneProbeAndDockMayStillBeDown() = runTest {
        val api = unreachableApi()
        networkUp.set(false)
        val waiting = launch { api.awaitDock(session, attempt = 0) }
        advanceTimeBy(300_000)
        assertEquals("без сети запросов нет", 0, requests.get())

        networkUp.set(true)
        changes.emit(Unit)
        runCurrent()
        assertEquals(1, requests.get())
        assertTrue(waiting.isActive)
        assertEquals(session, api.unreachableSession.value)

        dockUp.set(true)
        advanceTimeBy(3_001)
        assertFalse(waiting.isActive)
        assertEquals(2, requests.get())
        assertEquals(null, api.unreachableSession.value)
    }

    @Test
    fun repeatedFailuresBackOffAndCancellationStopsProbes() = runTest {
        val api = unreachableApi()
        val waiting = launch { api.awaitDock(session, attempt = 0) }
        advanceTimeBy(3_000L + 6_000 + 12_000 + 24_000 + 48_000 + 60_000 + 60_000 + 1)
        assertEquals(7, requests.get())
        waiting.cancel()
        advanceTimeBy(600_000)
        assertEquals(7, requests.get())
    }

    private suspend fun TestScope.unreachableApi(): LognaraApi {
        val api = api()
        api.activateSession(session)
        runCatching { api.getMe(session) }
        requests.set(0)
        return api
    }

    private fun api() = LognaraApi(
        client = OkHttpClient.Builder().dispatcher(Dispatcher(SameThreadExecutor())).addInterceptor { chain ->
            requests.incrementAndGet()
            if (!dockUp.get()) throw UnknownHostException("Dock is down")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"username":"alice","passkeys":0}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build(),
        hasNetwork = networkUp::get,
        networkChanges = changes,
    )

    /** Ответы приходят сразу, поэтому виртуальное время теста остаётся точным. */
    private class SameThreadExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() = Unit
        override fun shutdownNow(): List<Runnable> = emptyList()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }
}
