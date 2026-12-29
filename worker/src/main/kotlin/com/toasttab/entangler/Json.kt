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

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

@Suppress("NoRawJson")
internal fun parseObject(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

@Suppress("NoRawJson")
internal fun parseCommented(text: String): JsonObject? =
    runCatching { COMMENTED.parseToJsonElement(text) as? JsonObject }.getOrNull()

@OptIn(ExperimentalSerializationApi::class)
private val COMMENTED =
    Json {
        allowComments = true
        allowTrailingComma = true
    }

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
