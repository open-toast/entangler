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

package com.toasttab.entangler.log

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * One analyzer's result from a timed check.
 *
 * @property analyzer the analyzer's ID
 * @property outcome how the analysis ended
 * @property cached whether the worker already had the result cached
 * @property runMicros time spent in the analyzer, in microseconds
 * @property totalMicros time in microseconds from the request until the analyzer returned its
 *     result
 * @property note the analyzer's error message, or null if there was no error
 * @property found the line, column, rule and message for each finding
 */
@Serializable
data class TimedAnalysis(
    val analyzer: String,
    val outcome: String,
    val cached: Boolean,
    val runMicros: Long,
    val totalMicros: Long,
    val note: String?,
    val found: List<String>,
)

/**
 * The worker's reply to a timed check of a single file's contents. Includes each analyzer's findings and timings, or
 * the [error] that prevented the check.
 *
 * @property analyses each analyzer's result, or null if the file wasn't checked
 */
@Serializable
data class CheckTimings(
    val analyses: List<TimedAnalysis>? = null,
    val error: String? = null
) {
    /** Serializes the reply as JSON in the format the worker prints. */
    fun print(): String =
        TIMINGS.encodeToString(serializer(), this)

    companion object {
        /** Parses the worker's reply from [text], or returns null if it can't be decoded. */
        fun read(text: String): CheckTimings? =
            try {
                TIMINGS.decodeFromString(serializer(), text)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

private val TIMINGS =
    Json {
        ignoreUnknownKeys = true
    }
