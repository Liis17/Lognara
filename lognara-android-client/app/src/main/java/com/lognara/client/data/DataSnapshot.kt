package com.lognara.client.data

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Откуда и когда получен ответ. [from] и [to] задают диапазон, за который он действительно собран. */
data class DataSnapshot(
    val capturedAt: Long,
    val fromCache: Boolean,
    val from: String? = null,
    val to: String? = null,
)

internal data class DeviceJsonResult<T>(val value: T, val requestBody: JsonElement?, val snapshot: DataSnapshot)

internal fun dataSnapshot(capturedAt: Long, fromCache: Boolean, requestBody: JsonElement?): DataSnapshot {
    val request = requestBody as? JsonObject
    return DataSnapshot(
        capturedAt = capturedAt,
        fromCache = fromCache,
        from = (request?.get("from") as? JsonPrimitive)?.contentOrNull,
        to = (request?.get("to") as? JsonPrimitive)?.contentOrNull,
    )
}
