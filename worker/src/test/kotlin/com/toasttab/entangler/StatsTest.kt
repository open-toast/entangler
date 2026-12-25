package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

private const val HOUR_MILLIS = 3_600_000L

class StatsTest {
    private val directory = Files.createTempDirectory("stats")
    private val errors = CopyOnWriteArrayList<String>()
    private var now = 1_000 * HOUR_MILLIS

    @Test
    fun `reports the count and distribution of flushed values`() {
        stats().use { stats ->
            (1..100L).forEach { stats.record("queue length|lint", it) }
            stats.flush()

            val row = stats.report(1).lines().single { it.startsWith("| queue length, lint ") }

            val cells = row.trim('|').split('|').map { it.trim() }

            assertThat(cells).containsExactly("queue length, lint", "100", "51", "50", "90", "99", "100").inOrder()
        }
        assertThat(errors).isEmpty()
    }

    @Test
    fun `displays microseconds in milliseconds`() {
        stats().use { stats ->
            stats.record("analysis µs|lint", 36_000)
            stats.flush()

            assertThat(stats.report(1)).contains("| analysis ms, lint | 1 | 36.0 |")
        }
    }

    @Test
    fun `adds new stats to those saved by the previous worker`() {
        stats().use { it.record("hooks", 5) }

        stats().use { stats ->
            stats.record("hooks", 7)
            stats.flush()

            assertThat(stats.report(1)).contains("| hooks | 2 | 6 |")
        }
    }

    @Test
    fun `reports only the requested hours`() {
        stats().use { stats ->
            stats.record("early", 1)
            stats.flush()
            now += 3 * HOUR_MILLIS
            stats.record("late", 1)
            stats.flush()

            val recent = stats.report(2)

            assertThat(recent).contains("| late |")
            assertThat(recent).doesNotContain("| early |")
            assertThat(stats.report(4)).contains("| early |")
        }
    }

    @Test
    fun `returns empty stats when nothing has been recorded`() {
        stats().use { assertThat(it.report(1)).isEqualTo("no stats recorded yet\n") }
    }

    private fun stats() =
        Stats(Journal(directory, "stats"), { now }) { where, failure -> errors += "$where: $failure" }
}
