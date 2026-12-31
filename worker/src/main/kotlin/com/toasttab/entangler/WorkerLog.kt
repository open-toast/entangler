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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.InstantSource

internal class WorkerLog(
    private val file: Path,
    private val clock: InstantSource
) {
    private class Dropped(
        val lines: Int,
        val since: Instant,
        val why: String
    )

    private var dropped: Dropped? = null

    fun line(message: String) {
        val now = clock.instant()
        val before = synchronized(this) { dropped.also { dropped = null } }
        val lost =
            before?.let {
                "$now ${it.lines} ${if (it.lines == 1) "line was" else "lines were"} not written to this log since ${it.since}, " +
                    "the first for ${it.why}\n"
            }
        try {
            Files.writeString(file, "${lost.orEmpty()}$now $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        } catch (failure: Exception) {
            synchronized(this) {
                val later = dropped
                val lines = (before?.lines ?: 0) + (later?.lines ?: 0) + 1
                dropped = Dropped(lines, before?.since ?: later?.since ?: now, before?.why ?: later?.why ?: failure.toString())
            }
        }
    }

    fun failure(where: String, failure: Throwable) {
        val cause = generateSequence(failure) { it.cause }.last()
        line("error in $where: ${said(failure)}; cause: ${said(cause)}; at ${cause.stackTrace.take(FRAMES).joinToString(" < ")}")
    }

    private fun said(failure: Throwable): String {
        val message = failure.message?.trim()?.lineSequence()?.first()?.take(SAID)
        return if (message.isNullOrEmpty()) failure.javaClass.name else "${failure.javaClass.name}: $message"
    }
}

private const val FRAMES = 6
private const val SAID = 300
