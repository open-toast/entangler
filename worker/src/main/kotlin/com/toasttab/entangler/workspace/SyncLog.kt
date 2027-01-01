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

package com.toasttab.entangler.workspace

import com.toasttab.entangler.Journal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.InstantSource

internal class SyncLog(
    private val journal: Journal,
    private val clock: InstantSource
) {
    private class Dropped(
        val lines: Int,
        val since: Instant,
        val why: String
    )

    private var dropped: Dropped? = null

    fun line(entry: SyncEntry) {
        val before = synchronized(this) { dropped.also { dropped = null } }
        val lost = before?.let { Unwritten(it.lines, it.since.toString(), it.why).line() + "\n" }
        try {
            journal.append("${lost.orEmpty()}${entry.line()}")
        } catch (failure: Exception) {
            synchronized(this) {
                val later = dropped
                val lines = (before?.lines ?: 0) + (later?.lines ?: 0) + 1
                dropped = Dropped(lines, before?.since ?: later?.since ?: clock.instant(), before?.why ?: later?.why ?: failure.toString())
            }
        }
    }
}

@Serializable
internal class Unwritten(
    val unwritten: Int,
    val since: String,
    val why: String
) {
    fun line(): String =
        Json.encodeToString(this)
}
