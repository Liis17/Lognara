package com.lognara.client.data

import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LognaraApi(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build(),
    private val responseCache: DeviceResponseCache? = null,
    private val hasNetwork: () -> Boolean = { true },
    val networkChanges: Flow<Unit> = emptyFlow(),
) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).cache(null).build()
    @Volatile
    private var activeSession: DeviceSession? = null
    private val _unreachableSession = MutableStateFlow<DeviceSession?>(null)
    val unreachableSession = _unreachableSession.asStateFlow()

    @Volatile
    var onUnauthorized: ((DeviceSession) -> Unit)? = null

    internal suspend fun activateSession(session: DeviceSession?) {
        activeSession = session
        _unreachableSession.value = null
        responseCache?.activate(session)
    }

    suspend fun searchSavedLogs(session: DeviceSession, filter: SavedLogFilter): SavedLogResult =
        responseCache?.searchLogs(session, filter) ?: SavedLogResult(emptyList(), 0, 0)

    suspend fun pair(payload: PairPayload, deviceName: String): PairResult {
        val jsonBody = apiJson.encodeToString(PairRequest(payload.code, deviceName))
        return try {
            val request = Request.Builder()
                .url("${payload.url}/api/devices/pair")
                .header("Cache-Control", "no-store")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val response = execute(request, AUTH_RESPONSE_BODY_BYTES)
            parsePairResponse(response.status, response.body)
        } catch (_: ApiException.TooLarge) {
            PairResult.Failure(PairError.InvalidResponse)
        } catch (_: SocketTimeoutException) {
            PairResult.Failure(PairError.Timeout)
        } catch (_: IllegalArgumentException) {
            PairResult.Failure(PairError.Unknown)
        } catch (_: IOException) {
            PairResult.Failure(PairError.Network)
        }
    }

    suspend fun getMe(session: DeviceSession): MeResponse {
        val body = authenticatedResponse(session, "GET", DeviceApiRoutes.ME, maxResponseBytes = AUTH_RESPONSE_BODY_BYTES).body
        return decodeJson(body)
    }

    suspend fun disconnect(session: DeviceSession) {
        val response = authenticatedResponse(session, "DELETE", DeviceApiRoutes.DISCONNECT, maxResponseBytes = AUTH_RESPONSE_BODY_BYTES)
        if (response.status != 204) throw ApiException.Server(response.status, decodeError(response.body))
    }

    fun openLogsStream(session: DeviceSession, listener: LiveStreamListener): LiveConnection {
        val request = authenticatedRequest(session, "GET", DeviceApiRoutes.LIVE)
            .newBuilder()
            .header("Accept", "text/event-stream")
            .build()
        val source = EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                updateReachability(session, reachable = true)
                listener.onOpen()
            }

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) =
                listener.onEvent(type, data)

            override fun onClosed(eventSource: EventSource) = listener.onClosed()

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                val status = response?.code
                if (status == 401) onUnauthorized?.invoke(session)
                listener.onFailure(status)
            }
        })
        return LiveConnection { source.cancel() }
    }

    internal suspend inline fun <reified T> authenticatedJson(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement? = null,
        rollingWindow: Boolean = false,
    ): T = readJson(session, method, path, body, rollingWindow) { decodeJson<T>(it) }.value

    internal suspend inline fun <reified T> authenticatedJsonWithRequest(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement? = null,
        rollingWindow: Boolean = true,
    ): DeviceJsonResult<T> = readJson(session, method, path, body, rollingWindow) { decodeJson<T>(it) }

    private suspend fun <T> readJson(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement?,
        rollingWindow: Boolean,
        decode: (String) -> T,
    ): DeviceJsonResult<T> {
        val cache = responseCache?.takeIf { DeviceApiRoutes.isCacheableRead(method, path) }
        if (cache == null) {
            val value = decode(authenticated(session, method, path, body))
            return DeviceJsonResult(value, body, dataSnapshot(System.currentTimeMillis(), fromCache = false, body))
        }
        val key = deviceResponseKey(method, path, body, rollingWindow)
        val requestEpoch = cache.epoch
        val responseBody = try {
            authenticated(session, method, path, body)
        } catch (offline: ApiException.Offline) {
            val snapshot = cache.read(session, key) ?: throw offline
            val value = try {
                decode(snapshot.body)
            } catch (_: ApiException.InvalidResponse) {
                throw offline
            }
            val request = snapshot.requestBody ?: body
            return DeviceJsonResult(value, snapshot.requestBody, dataSnapshot(snapshot.capturedAt, fromCache = true, request))
        }
        val capturedAt = System.currentTimeMillis()
        val value = decode(responseBody)
        cache.write(session, key, DeviceResponseSnapshot(responseBody, body.takeIf { rollingWindow }, capturedAt), requestEpoch)
        return DeviceJsonResult(value, body, dataSnapshot(capturedAt, fromCache = false, body))
    }

    suspend fun authenticated(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement? = null,
    ): String = authenticatedResponse(session, method, path, body).body

    private suspend fun authenticatedResponse(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement? = null,
        maxResponseBytes: Int = DATA_RESPONSE_BODY_BYTES,
    ): ApiHttpResponse {
        val request = authenticatedRequest(session, method, path, body)
        val response = try {
            if (!canReachDock(session)) {
                throw ApiException.Offline()
            }
            execute(request, maxResponseBytes, skipRedirectAndUnauthorizedBodies = true)
        } catch (exception: IOException) {
            currentCoroutineContext().ensureActive()
            if (exception is SSLException || (exception is ApiException && exception !is ApiException.Offline)) {
                throw exception
            }
            updateReachability(session, reachable = false)
            throw if (exception is ApiException.Offline) exception else ApiException.Offline(exception)
        }
        updateReachability(session, reachable = true)
        if (response.status in 300..399) throw ApiException.Redirect
        if (response.status == 401) {
            onUnauthorized?.invoke(session)
            throw ApiException.Unauthorized
        }
        if (response.status !in 200..299) throw ApiException.Server(response.status, decodeError(response.body))
        return response
    }

    /** Dock на самом устройстве доступен и без сети. */
    private fun canReachDock(session: DeviceSession): Boolean = isLoopback(session) || hasNetwork()

    fun isLoopback(session: DeviceSession): Boolean =
        session.serverUrl.toHttpUrl().host in setOf("localhost", "127.0.0.1")

    /**
     * Ждёт, пока Dock снова ответит на авторизованный запрос. Появление сети только ускоряет
     * проверку: сам Dock при этом может оставаться недоступным. [attempt] растёт, если Dock
     * отвечает на проверку, но данные загрузить не удаётся.
     */
    internal suspend fun awaitDock(session: DeviceSession, attempt: Int) {
        if (attempt == 0 && _unreachableSession.value != session) return
        coroutineScope {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val listener = launch { networkChanges.collect { changes.trySend(Unit) } }
            var delayMillis = (FIRST_PROBE_MILLIS shl attempt.coerceIn(0, 5)).coerceAtMost(MAX_PROBE_MILLIS)
            while (true) {
                val changed = withTimeoutOrNull(delayMillis) { changes.receive() } != null
                delayMillis = if (changed) FIRST_PROBE_MILLIS else (delayMillis * 2).coerceAtMost(MAX_PROBE_MILLIS)
                if (!canReachDock(session)) continue
                try {
                    getMe(session)
                    break
                } catch (_: ApiException.Unauthorized) {
                    awaitCancellation()
                } catch (_: IOException) {
                    // Dock ещё недоступен.
                }
            }
            listener.cancel()
        }
    }

    private fun updateReachability(session: DeviceSession, reachable: Boolean) {
        if (activeSession == session) _unreachableSession.value = if (reachable) null else session
    }

    private fun authenticatedRequest(
        session: DeviceSession,
        method: String,
        path: String,
        body: JsonElement? = null,
    ): Request {
        val builder = Request.Builder()
            .url("${session.serverUrl}$path")
            .header("Cache-Control", "no-store")
            .header("Authorization", "Bearer ${session.token}")
        return when (method) {
            "GET" -> builder.get().build()
            "POST" -> builder.post((body?.toString() ?: "").toRequestBody(JSON_MEDIA_TYPE)).build()
            "DELETE" -> builder.delete().build()
            else -> throw IllegalArgumentException("Unsupported device API method")
        }
    }

    private fun decodeError(body: String): String = try {
        apiJson.decodeFromString<ApiErrorBody>(body).error
    } catch (_: Exception) {
        ""
    }

    private inline fun <reified T> decodeJson(body: String): T = try {
        apiJson.decodeFromString<T>(body)
    } catch (_: SerializationException) {
        throw ApiException.InvalidResponse
    } catch (_: IllegalArgumentException) {
        throw ApiException.InvalidResponse
    }

    private fun readBody(response: Response, maxBytes: Int): String {
        val bytes = response.body.byteStream().readNBytes(maxBytes + 1)
        if (bytes.size > maxBytes) throw ApiException.TooLarge
        return String(bytes, StandardCharsets.UTF_8)
    }

    private suspend fun execute(
        request: Request,
        maxResponseBytes: Int,
        skipRedirectAndUnauthorizedBodies: Boolean = false,
    ): ApiHttpResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val body = if (skipRedirectAndUnauthorizedBodies && (it.code == 401 || it.code in 300..399)) {
                            ""
                        } else {
                            try {
                                readBody(it, maxResponseBytes)
                            } catch (exception: IOException) {
                                if (!skipRedirectAndUnauthorizedBodies || it.isSuccessful || exception is ApiException) {
                                    throw exception
                                }
                                // An interrupted error body must not hide the HTTP status already received.
                                ""
                            }
                        }
                        ApiHttpResponse(it.code, body)
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (exception: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(exception)
                }
            }
        })
    }

    private data class ApiHttpResponse(val status: Int, val body: String)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val FIRST_PROBE_MILLIS = 3_000L
        const val MAX_PROBE_MILLIS = 60_000L
        const val AUTH_RESPONSE_BODY_BYTES = 1024 * 1024
        const val DATA_RESPONSE_BODY_BYTES = 4 * 1024 * 1024
    }
}

sealed class ApiException(cause: IOException? = null) : IOException(cause) {
    class Offline(cause: IOException? = null) : ApiException(cause)
    data object Unauthorized : ApiException()
    data object InvalidResponse : ApiException()
    data object Redirect : ApiException()
    data object TooLarge : ApiException()
    data class Server(val status: Int, val code: String) : ApiException()
}
