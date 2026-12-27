package com.toasttab.entangler.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Parses one JSON object per line in [lines], skipping lines that contain anything else. */
fun objects(lines: Sequence<String>): List<JsonObject> =
    lines.mapNotNull { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }.toList()

/** Returns the first session ID in the harness output [events], or null if no event specifies one. */
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event -> SESSION_KEYS.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } } }

/** Returns the string at [key], or null if none is present. */
fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Returns the object at [key], or an empty object if none is present. */
fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }

private val SESSION_KEYS = listOf("session_id", "thread_id")
