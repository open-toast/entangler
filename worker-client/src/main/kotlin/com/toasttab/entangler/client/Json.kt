/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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

/** Returns the string at [key], or null if none is present. */
fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Returns the string at [key] or throws if the key is missing or the value isn't a string. */
fun JsonObject.need(key: String): String =
    text(key) ?: error("no string \"$key\" among ${keys.joinToString(", ")}")

/** Returns the number at [key], or null if none is present. */
fun JsonObject.number(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

/** Returns the object at [key], or an empty object if none is present. */
fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

fun JsonObject.texts(key: String): List<String> =
    items(key).mapNotNull { (it as? JsonPrimitive)?.takeIf { text -> text.isString }?.contentOrNull }

fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }
