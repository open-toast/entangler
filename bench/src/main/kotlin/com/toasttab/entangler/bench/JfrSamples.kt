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

package com.toasttab.entangler.bench

internal data class JfrEvent(
    val kind: String,
    val fields: Map<String, String>,
    val frames: List<String>,
)

internal fun events(lines: Sequence<String>, kinds: Collection<String>): Sequence<JfrEvent> =
    sequence {
        var kind: String? = null
        var fields = emptyMap<String, String>()
        var frames = emptyList<String>()
        for (line in lines) {
            val name = line.substringBefore(" ")
            val current = kind
            if (name in kinds) {
                kind = name
                fields = emptyMap()
                frames = emptyList()
            } else if (current != null && line.startsWith("}")) {
                yield(JfrEvent(current, fields, frames))
                kind = null
            } else if (current != null) {
                val frame = FRAME.matchAt(line, 0)
                val field = FIELD.matchAt(line, 0)
                if (frame != null) {
                    frames = frames + frame.groupValues[1]
                } else if (field != null) {
                    fields = fields + (field.groupValues[1] to field.groupValues[2])
                }
            }
        }
    }

internal fun threadName(value: String?): String? =
    THREAD.matchAt(value.orEmpty(), 0)?.groupValues?.get(1)

internal fun stacks(lines: Sequence<String>, thread: Regex): Sequence<List<String>> =
    events(lines, SAMPLES)
        .filter { event -> event.frames.isNotEmpty() && threadName(event.fields["sampledThread"])?.let { thread.matches(it) } == true }
        .map { it.frames.reversed() }

internal fun classOf(frame: String): String =
    frame.substringBeforeLast(".")

internal const val NATIVE_SAMPLE = "jdk.NativeMethodSample"
internal val SAMPLES = listOf("jdk.ExecutionSample", NATIVE_SAMPLE)
private val FIELD = Regex("\\s+(\\w+) = (.*)")
private val FRAME = Regex("\\s+([\\w.$<>\\-]+)\\(.*\\)")
private val THREAD = Regex("\"([^\"]*)\"")
