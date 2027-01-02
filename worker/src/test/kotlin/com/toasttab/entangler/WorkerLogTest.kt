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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines

class WorkerLogTest(
    @TempDir temporary: Path
) {
    private val file = temporary.resolve("worker-log").createDirectories().resolve("worker.log")
    private var time = Instant.parse("2026-01-01T00:00:00Z")
    private val log = WorkerLog(file) { time }

    @Test
    fun `appends each log line with a timestamp`() {
        log.line("ready")
        time += Duration.ofMinutes(1)
        log.line("idle exit")

        assertThat(file.readLines()).containsExactly("2026-01-01T00:00:00Z ready", "2026-01-01T00:01:00Z idle exit").inOrder()
    }

    @Test
    fun `silently drops unwritable log lines and includes the count in the next successful write`() {
        val directory = file.resolveSibling("later")
        val unwritable = WorkerLog(directory.resolve("worker.log")) { time }

        unwritable.line("first")
        time += Duration.ofMinutes(1)
        unwritable.failure("lint on A.kt", IllegalStateException())
        directory.createDirectories()
        time += Duration.ofMinutes(1)
        unwritable.line("third")
        unwritable.line("fourth")

        assertThat(directory.resolve("worker.log").readLines())
            .containsExactly(
                "2026-01-01T00:02:00Z 2 lines were not written to this log since 2026-01-01T00:00:00Z, the first for " +
                    "java.nio.file.NoSuchFileException: ${directory.resolve("worker.log")}",
                "2026-01-01T00:02:00Z third",
                "2026-01-01T00:02:00Z fourth",
            )
            .inOrder()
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

    @Test
    fun `logs only the start of the first line when an exception message contains a file`() {
        val long = "x".repeat(400)
        val cause = IllegalArgumentException("  no signature for: {\n    private val secret = 1\n}")
        val failure = IllegalStateException("$long\nfun body() = secret", cause)

        log.failure("detekt on A.kt", failure)

        val logged = file.readLines().single().substringAfter(' ')
        assertThat(logged)
            .startsWith(
                "error in detekt on A.kt: java.lang.IllegalStateException: ${"x".repeat(300)}; " +
                    "cause: java.lang.IllegalArgumentException: no signature for: {; at "
            )
        assertThat(logged).doesNotContain("secret")
    }

    @Test
    fun `logs the exception type when there is no message`() {
        log.failure("lint on A.kt", IllegalStateException())

        assertThat(
            file.readLines().single().substringAfter(' ')
        ).startsWith("error in lint on A.kt: java.lang.IllegalStateException; cause: java.lang.IllegalStateException; at ")
    }
}
