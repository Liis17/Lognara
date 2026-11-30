package com.lognara.client.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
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

@Serializable
internal data class DeviceResponseSnapshot(val body: String, val requestBody: JsonElement?)

class DeviceResponseCache(private val directory: File) {
    private val lock = Any()
    private var activeSession: String? = null

    internal suspend fun activate(session: DeviceSession?) = onDisk {
        val scope = session?.let(::sessionKey)
        activeSession = scope
        directory.listFiles()?.forEach { file ->
            if (scope == null || !file.name.startsWith("${scope}_")) file.delete()
        }
    }

    internal suspend fun read(session: DeviceSession, key: String): DeviceResponseSnapshot? = onDisk {
        val file = fileFor(session, key) ?: return@onDisk null
        if (file.length() !in 1..MAX_BYTES) return@onDisk null
        try {
            apiJson.decodeFromString<DeviceResponseSnapshot>(file.readText())
        } catch (_: SerializationException) {
            file.delete()
            null
        }
    }

    internal suspend fun write(session: DeviceSession, key: String, snapshot: DeviceResponseSnapshot) = onDisk {
        val file = fileFor(session, key) ?: return@onDisk
        val contents = apiJson.encodeToString(snapshot)
        directory.mkdirs()
        val pending = File(directory, "pending")
        try {
            pending.writeText(contents)
            if (pending.length() > MAX_BYTES) return@onDisk
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            var bytes = 0L
            directory.listFiles()?.sortedByDescending(File::lastModified)?.forEachIndexed { index, entry ->
                bytes += entry.length()
                if (index >= MAX_ENTRIES || bytes > MAX_BYTES) entry.delete()
            }
        } finally {
            pending.delete()
        }
    }

    private fun fileFor(session: DeviceSession, key: String): File? {
        val scope = sessionKey(session)
        return if (activeSession == scope) File(directory, "${scope}_$key") else null
    }

    private suspend fun <T> onDisk(block: () -> T): T? = withContext(Dispatchers.IO) {
        try {
            synchronized(lock, block)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private companion object {
        const val MAX_ENTRIES = 128
        const val MAX_BYTES = 32L * 1024 * 1024
    }
}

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
