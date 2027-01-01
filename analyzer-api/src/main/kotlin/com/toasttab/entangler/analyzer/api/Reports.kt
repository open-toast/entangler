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

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Decodes this section into the class the analyzer defines for its sync reader's output. Ignores unknown fields, uses the
 * default for a required field set to null, and converts numbers and booleans to strings where the class expects text.
 * Throws a `SerializationException` if the section has an incompatible structure, causing the worker to skip that section.
 */
inline fun <reified T> JsonObject.reported(): T =
    REPORTS.decodeFromJsonElement<T>(this)

/**
 * Files reported by a sync under [path], relative to the checkout. Files must match [includes] and match none of
 * [excludes]. If [listed] is true, [path] identifies a single file the build listed at configuration time.
 */
@Serializable
class TreeReport @SkippedByGeneratedSerializer constructor() {
    val path: String = ""
    val includes: List<String> = emptyList()
    val excludes: List<String> = emptyList()
    val listed: Boolean = false
}

@PublishedApi
internal val REPORTS =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }
