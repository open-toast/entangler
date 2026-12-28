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

package com.toasttab.entangler.analyzer.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Returns the string at [key], or null if none is present. */
fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/** Returns the boolean at [key], or false if absent. */
fun JsonObject.bool(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

fun JsonObject.obj(key: String): JsonObject? =
    this[key] as? JsonObject

/** Returns the array at [key] as a list, or an empty list if absent. */
fun JsonObject.list(key: String): List<JsonElement> =
    (this[key] as? JsonArray).orEmpty()

/** Returns the strings in the array at [key]. */
fun JsonObject.strings(key: String): List<String> =
    list(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

/** Returns a list of strings for each nested array at [key]. */
fun JsonObject.lists(key: String): List<List<String>> =
    list(key).filterIsInstance<JsonArray>().map { inner -> inner.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
