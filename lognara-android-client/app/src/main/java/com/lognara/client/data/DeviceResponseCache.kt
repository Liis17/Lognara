package com.lognara.client.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull

/** [capturedAt] отсутствует только в открытых снимках прежних версий. */
@Serializable
internal data class DeviceResponseSnapshot(
    val body: String,
    val requestBody: JsonElement?,
    val capturedAt: Long = 0,
)

data class CacheLimits(
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val maxAgeMillis: Long? = null,
) {
    companion object {
        const val DEFAULT_MAX_BYTES = 32L * 1024 * 1024
    }
}

data class CacheUsage(val bytes: Long, val entries: Int)

/**
 * Снимки ответов чтения, сжатые и зашифрованные [cipher]. Имя файла связывает снимок с сессией
 * и запросом и передаётся как AAD, поэтому переставленный файл не расшифруется.
 */
class DeviceResponseCache(
    private val directory: File,
    private val cipher: ResponseCipher,
    private val now: () -> Long = System::currentTimeMillis,
    private val limits: suspend () -> CacheLimits = { CacheLimits() },
) {
    private val lock = Any()
    private var activeSession: String? = null

    /** Растёт при смене сессии и очистке: ответ на более ранний запрос уже не сохраняется. */
    @Volatile
    internal var epoch = 0L
        private set

    internal suspend fun activate(session: DeviceSession?) {
        val limits = limits()
        onDisk {
            val scope = session?.let(::sessionKey)
            epoch++
            activeSession = scope
            files().forEach { file ->
                val current = scope != null && (file.name.startsWith(currentPrefix(scope)) || file.name.startsWith("${scope}_"))
                if (!current) file.delete()
            }
            if (session == null || scope == null) {
                cipher.clear()
            } else {
                migrateOpenSnapshots(session, scope, limits)
                trimTo(limits)
            }
        }
    }

    internal suspend fun read(session: DeviceSession, key: String): DeviceResponseSnapshot? {
        val limits = limits()
        return onDisk { fileFor(session, key)?.let { readFile(it, limits) } }
    }

    internal suspend fun write(session: DeviceSession, key: String, snapshot: DeviceResponseSnapshot, requestEpoch: Long) {
        val limits = limits()
        onDisk {
            val file = fileFor(session, key)
            if (file != null && requestEpoch == epoch) {
                writeFile(file, snapshot, limits)
                trimTo(limits)
            }
        }
    }

    /** Читает снимки по одному, чтобы не держать кеш в памяти и не блокировать запись надолго. */
    internal suspend fun searchLogs(session: DeviceSession, filter: SavedLogFilter): SavedLogResult {
        val limits = limits()
        val scope = sessionKey(session)
        val search = SavedLogSearch(filter)
        val names = onDisk {
            files().filter { it.name.startsWith(currentPrefix(scope)) }.sortedByDescending(File::lastModified).map(File::getName)
        }
        names.orEmpty().forEach { name ->
            val snapshot = onDisk { if (activeSession == scope) readFile(File(directory, name), limits) else null }
            if (snapshot != null) withContext(Dispatchers.Default) { search.add(snapshot) }
        }
        return search.result()
    }

    /** Удаляет снимки, но оставляет сессию активной. */
    suspend fun clear() {
        onDisk {
            epoch++
            files().forEach(File::delete)
        }
    }

    suspend fun trim() {
        val limits = limits()
        onDisk { trimTo(limits) }
    }

    suspend fun usage(): CacheUsage = onDisk {
        val files = files()
        CacheUsage(files.sumOf(File::length), files.size)
    } ?: CacheUsage(0, 0)

    private fun readFile(file: File, limits: CacheLimits): DeviceResponseSnapshot? {
        if (!file.isFile) return null
        val snapshot = try {
            val plaintext = cipher.decrypt(file.readBytes(), file.name.toByteArray())
            GZIPInputStream(plaintext.inputStream()).use { it.reader().readText() }
                .let { apiJson.decodeFromString<DeviceResponseSnapshot>(it) }
        } catch (_: AEADBadTagException) {
            null
        } catch (_: UnrecoverableKeyException) {
            null
        } catch (_: SerializationException) {
            null
        }
        if (snapshot == null || isExpired(snapshot.capturedAt, limits)) {
            file.delete()
            return null
        }
        return snapshot
    }

    private fun writeFile(file: File, snapshot: DeviceResponseSnapshot, limits: CacheLimits) {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(apiJson.encodeToString(snapshot).toByteArray()) }
        val encrypted = cipher.encrypt(compressed.toByteArray(), file.name.toByteArray())
        if (encrypted.size > limits.maxBytes) return
        directory.mkdirs()
        val pending = File(directory, "pending")
        try {
            pending.writeBytes(encrypted)
            pending.setLastModified(snapshot.capturedAt)
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    /** Прежние версии хранили открытый JSON в файлах `<сессия>_<запрос>`. */
    private fun migrateOpenSnapshots(session: DeviceSession, scope: String, limits: CacheLimits) {
        files().filter { it.name.startsWith("${scope}_") }.forEach { open ->
            val capturedAt = open.lastModified()
            val target = File(directory, fileName(session, open.name.removePrefix("${scope}_")))
            if (!isExpired(capturedAt, limits) && target.lastModified() < capturedAt) {
                try {
                    val snapshot = apiJson.decodeFromString<DeviceResponseSnapshot>(open.readText())
                    writeFile(target, snapshot.copy(capturedAt = capturedAt), limits)
                } catch (_: SerializationException) {
                    // Повреждённый снимок не переносится.
                }
            }
            open.delete()
        }
    }

    private fun trimTo(limits: CacheLimits) {
        var bytes = 0L
        files().sortedByDescending(File::lastModified).forEachIndexed { index, entry ->
            bytes += entry.length()
            if (index >= MAX_ENTRIES || bytes > limits.maxBytes || isExpired(entry.lastModified(), limits)) entry.delete()
        }
    }

    private fun isExpired(capturedAt: Long, limits: CacheLimits): Boolean =
        limits.maxAgeMillis != null && now() - capturedAt > limits.maxAgeMillis

    private fun files(): List<File> = directory.listFiles()?.asList().orEmpty()

    private fun fileFor(session: DeviceSession, key: String): File? =
        if (activeSession == sessionKey(session)) File(directory, fileName(session, key)) else null

    private suspend fun <T> onDisk(block: () -> T): T? = withContext(Dispatchers.IO) {
        try {
            synchronized(lock, block)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        }
    }

    private companion object {
        const val MAX_ENTRIES = 128
    }
}

private fun currentPrefix(scope: String) = "v2_${scope}_"

/** Токен входит в хеш запроса, чтобы фильтры нельзя было подобрать по имени файла. */
private fun fileName(session: DeviceSession, key: String): String =
    currentPrefix(sessionKey(session)) + digest(buildJsonArray {
        add(JsonPrimitive(session.token))
        add(JsonPrimitive(key))
    }.toString())

internal fun deviceResponseKey(method: String, path: String, body: JsonElement?, rollingWindow: Boolean): String {
    val request = if (rollingWindow && body is JsonObject) {
        val from = (body["from"] as? JsonPrimitive)?.contentOrNull
        val to = (body["to"] as? JsonPrimitive)?.contentOrNull
        if (from != null && to != null) {
            val duration = Duration.between(Instant.parse(from), Instant.parse(to))
            val fields = body - setOf("from", "to") + ("window_duration" to JsonPrimitive(duration.toString()))
            val filters = body["filters"] as? JsonObject
            val levels = filters?.get("level") as? JsonArray
            if (levels == null) {
                JsonObject(fields)
            } else {
                val sortedFilters = JsonObject(filters + ("level" to JsonArray(levels.sortedBy(JsonElement::toString))))
                JsonObject(fields + ("filters" to sortedFilters))
            }
        } else {
            body
        }
    } else {
        body
    }
    return digest(buildJsonArray {
        add(JsonPrimitive(method))
        add(JsonPrimitive(path))
        if (request != null) add(request)
    }.toString())
}

private fun sessionKey(session: DeviceSession): String = digest(buildJsonArray {
    add(JsonPrimitive(session.serverUrl))
    add(JsonPrimitive(session.deviceId))
    add(JsonPrimitive(session.token))
}.toString())

private fun digest(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
