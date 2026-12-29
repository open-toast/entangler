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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Instant
import kotlin.io.path.readLines

class WorkerLogTest {
    private val file = Files.createTempDirectory("worker-log").resolve("worker.log")
    private val log = WorkerLog(file)

    @Test
    fun `appends each log line with a timestamp`() {
        log.line("ready")
        log.line("idle exit")

        val lines = file.readLines()

        assertThat(lines.map { it.substringAfter(' ') }).containsExactly("ready", "idle exit").inOrder()
        assertThat(lines.map { Instant.parse(it.substringBefore(' ')) }).isInOrder()
    }

    @Test
    fun `logs the failure location, root cause and stack frames`() {
        val cause = IllegalStateException("no such jar")
        val failure = RuntimeException("analysis failed", cause)

        log.failure("lint on A.kt", failure)

        val logged = file.readLines().single().substringAfter(' ')
        assertThat(logged).startsWith("error in lint on A.kt: $failure; cause: $cause; at ")
        assertThat(logged.substringAfter("; at ").split(" < ").first()).startsWith("${WorkerLogTest::class.java.name}.")
        assertThat(logged.substringAfter("; at ").split(" < ").size).isAtMost(6)
    }
}
