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
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

private val HOUR = Duration.ofHours(1)

class StatsTest {
    private val directory = Files.createTempDirectory("stats")
    private val errors = CopyOnWriteArrayList<String>()
    private var now = Instant.EPOCH + Duration.ofDays(40)

    @Test
    fun `reports the count and distribution of flushed values`() {
        stats().use { stats ->
            (1..100L).forEach { stats.record("queue length|lint", it) }
            stats.flush()

            val row = stats.report(HOUR).lines().single { it.startsWith("| queue length, lint ") }

            val cells = row.trim('|').split('|').map { it.trim() }

            assertThat(cells).containsExactly("queue length, lint", "100", "51", "50", "90", "99", "100").inOrder()
        }
        assertThat(errors).isEmpty()
    }

    @Test
    fun `displays microseconds in milliseconds`() {
        stats().use { stats ->
            stats.record("analysis µs|lint", Duration.ofMillis(36))
            stats.flush()

            assertThat(stats.report(HOUR)).contains("| analysis ms, lint | 1 | 36.0 |")
        }
    }

    @Test
    fun `adds new stats to those saved by the previous worker`() {
        stats().use { it.record("hooks", 5) }

        stats().use { stats ->
            stats.record("hooks", 7)
            stats.flush()

            assertThat(stats.report(HOUR)).contains("| hooks | 2 | 6 |")
        }
    }

    @Test
    fun `reports only the requested hours`() {
        stats().use { stats ->
            stats.record("early", 1)
            stats.flush()
            now += Duration.ofHours(3)
            stats.record("late", 1)
            stats.flush()

            val recent = stats.report(Duration.ofHours(2))

            assertThat(recent).contains("| late |")
            assertThat(recent).doesNotContain("| early |")
            assertThat(stats.report(Duration.ofHours(4))).contains("| early |")
        }
    }

    @Test
    fun `reports flush failures without propagating them`() {
        stats().use { stats ->
            stats.record("hooks", 7)
            directory.toFile().deleteRecursively()
            Files.writeString(directory, "in the way")

            stats.flush()

            assertThat(errors.single()).startsWith("stats: java.nio.file.")
            Files.delete(directory)
        }
    }

    @Test
    fun `returns empty stats when nothing has been recorded`() {
        stats().use { assertThat(it.report(HOUR)).isEqualTo("no stats recorded yet\n") }
    }

    private fun stats() =
        Stats(Journal(directory, "stats"), { now }) { where, failure -> errors += "$where: $failure" }

    @Test
    fun `skips stats lines that do not contain a flushed series`() {
        stats().use { stats ->
            stats.record("hooks", 7)
            stats.flush()
            Files.writeString(Journal(directory, "stats").file, "not a series\n{\"at\": \"then\"}\n", StandardOpenOption.APPEND)

            assertThat(stats.report(HOUR)).contains("| hooks | 1 | 7 |")
        }
        assertThat(errors).isEmpty()
    }
}
