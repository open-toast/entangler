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
import com.toasttab.entangler.harness.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines

private val HOUR = Duration.ofHours(1)

private class Halting(
    directory: Path
) : Journal(directory, "stats") {
    val reached = CountDownLatch(1)
    val released = CountDownLatch(1)
    private val appended = AtomicInteger()

    override fun append(line: String) {
        if (appended.incrementAndGet() == 2) {
            reached.countDown()
            released.await()
        }
        super.append(line)
    }
}

@Timeout(60)
class StatsTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("stats").createDirectories()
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

    private fun stats(journal: Journal = Journal(directory, "stats")) =
        Stats(journal, { now }) { where, failure -> errors += "$where: $failure" }

    private fun <T> beside(work: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        val thread = Thread.ofPlatform().start { result.complete(work()) }
        await { result.isDone || thread.state == Thread.State.WAITING }
        return result
    }

    @Test
    fun `a report requested midway through a flush includes all series in that flush`() {
        val journal = Halting(directory)
        stats(journal).use { stats ->
            stats.record("hooks", 7)
            stats.record("runs", 9)
            val flushing = CompletableFuture.runAsync(stats::flush)
            journal.reached.await()

            val reported = beside { stats.report(HOUR) }
            journal.released.countDown()
            flushing.join()

            assertThat(reported.join().lines().drop(2)).containsAtLeast("| hooks | 1 | 7 | 7 | 7 | 7 | 7 |", "| runs | 1 | 9 | 9 | 9 | 9 | 9 |")
        }
        assertThat(errors).isEmpty()
    }

    @Test
    fun `a concurrent flush writes all its lines after the first flush finishes`() {
        val journal = Halting(directory)
        stats(journal).use { stats ->
            stats.record("hooks", 7)
            stats.record("runs", 9)
            val first = CompletableFuture.runAsync(stats::flush)
            journal.reached.await()
            stats.record("hooks", 8)
            stats.record("runs", 10)
            now += HOUR

            val second = beside(stats::flush)
            journal.released.countDown()
            first.join()
            second.join()

            val stamps = journal.file.readLines().map { it.substringAfter("\"at\":").substringBefore(',').toLong() }
            assertThat(stamps).hasSize(4)
            assertThat(stamps).isInOrder()
        }
        assertThat(errors).isEmpty()
    }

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
