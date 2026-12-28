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

package com.toasttab.entangler

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal fun parseObject(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.bool(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.obj(key: String): JsonObject? =
    this[key] as? JsonObject

internal fun JsonObject.list(key: String): List<JsonElement> =
    (this[key] as? JsonArray).orEmpty()

internal fun JsonObject.strings(key: String): List<String> =
    list(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

internal fun JsonObject.lists(key: String): List<List<String>> =
    list(key).filterIsInstance<JsonArray>().map { inner -> inner.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }

internal fun readJsonObject(input: InputStream): String? {
    val buffer = ByteArrayOutputStream()
    var depth = 0
    var inString = false
    var escaped = false
    while (true) {
        val byte = input.read()
        if (byte < 0) {
            return null
        }
        if (depth == 0 && byte != '{'.code) {
            continue
        }
        buffer.write(byte)
        when {
            escaped -> escaped = false
            inString && byte == '\\'.code -> escaped = true
            byte == '"'.code -> inString = !inString
            !inString && byte == '{'.code -> depth++
            !inString && byte == '}'.code -> depth--
        }
        if (depth == 0) {
            return buffer.toString(Charsets.UTF_8)
        }
    }
}
