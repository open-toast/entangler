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

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories

private val STAGE =
    Stage(
        wall = mapOf(0 to listOf(10.0, 20.0, 30.0), 1 to listOf(40.0)),
        elapsed = 2.0,
        cores = 1.5,
        collecting = 0.25,
        inside = mapOf("detekt" to listOf(1.0, 3.0)),
        total = mapOf("detekt" to listOf(2.0, 4.0)),
        problems = emptyMap(),
    )
private const val HEADER =
    "| Sessions | Checks/s | Wall p50 / p90 / p99 ms | Slowdown, median / worst session | Processor time against alone | " +
        "spotless | detekt | CPU cores | GC pauses | Heap / metaspace / resident MB |"

private fun FakeWorker.listing(): List<String> =
    listOf(files("A.kt", "B.kt").toString(), "--files", home.resolve("files.txt").toString())

class LoadTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `formats CPU time in days, hours, minutes and seconds`() {
        assertThat(processorSeconds("  0:01.50\n")).isEqualTo(1.5)
        assertThat(processorSeconds("12:03.25")).isEqualTo(723.25)
        assertThat(processorSeconds("1:02:03.25")).isEqualTo(3723.25)
        assertThat(processorSeconds("2-01:00:00")).isEqualTo(176_400.0)
        assertThat(processorSeconds("")).isEqualTo(0.0)
    }

    @Test
    fun `shows checks per second, wall times, slowdown, CPU time and per-analyzer times`() {
        val cells = loadCells(2, STAGE, mapOf(0 to 10.0, 1 to 10.0), mapOf(0 to 0.5, 1 to 0.5), listOf("detekt", "lint"))

        assertThat(cells).containsExactly("2", "2.0", "25 / 40 / 40", "3.00 / 4.00", "1.50", "3 / 4 (2)", "0 / 0 (0)", "1.5", "0.2%").inOrder()
    }

    @Test
    fun `leaves slowdown and CPU comparisons blank without solo measurements`() {
        assertThat(loadCells(2, STAGE, emptyMap(), emptyMap(), emptyList()))
            .containsExactly("2", "2.0", "25 / 40 / 40", "", "", "1.5", "0.2%")
            .inOrder()
        assertThat(loadCells(2, STAGE, mapOf(0 to 0.0, 1 to 20.0), emptyMap(), emptyList())[3]).isEqualTo("2.00 / 2.00")
    }

    @Test
    fun `runs one session per index on its own file until time runs out`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt")
        val sessions = Sessions(fake.client, listed(fake.home.resolve("files.txt"), worktree))
        fake.checked.clear()
        fake.inStep(3, Duration.ofMillis(50), " load ")

        val stage = sessions.stage(listOf(0, 1, 2), Duration.ofMillis(100), 0.0)

        assertThat(sessions.analyzers).containsExactly("spotless", "detekt").inOrder()
        assertThat(stage.wall.keys).containsExactly(0, 1, 2)
        assertThat(stage.wall.values.toSet()).containsExactly(listOf(50.0, 50.0))
        assertThat(stage.elapsed).isEqualTo(0.1)
        assertThat(stage.cores).isEqualTo(0.0)
        assertThat(stage.collecting).isEqualTo(0.0)
        assertThat(stage.inside.getValue("detekt").toSet()).containsExactly(2.0)
        assertThat(stage.total.getValue("spotless").toSet()).containsExactly(3.0)
        assertThat(stage.inside.getValue("detekt")).hasSize(stage.wall.values.sumOf { it.size })
        assertThat(stage.problems).isEmpty()
        assertThat(fake.checked.take(3).map { it.first.substringAfterLast("/") }).containsExactly("A.kt", "B.kt", "A.kt").inOrder()
        assertThat(fake.checked.take(3).map { it.second.lines()[2].substringBefore(" ", "") }.toSet()).containsExactly("//")
        assertThat(fake.checked.count { " load " in it.second }).isEqualTo(stage.wall.values.sumOf { it.size })
        assertThat(fake.checked.map { it.second }.toSet()).hasSize(fake.checked.size - 1)
    }

    @Test
    fun `counts non-OK analyses and pauses between checks in each session`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        fake.answer = { _, _ -> reply(analysis("lint", "FAILED", note = "it broke " + "x".repeat(80))) }
        val sessions = Sessions(fake.client, listed(fake.home.resolve("files.txt"), worktree))

        val stage = sessions.stage(listOf(0), Duration.ofMillis(200), 100.0)

        assertThat(stage.problems.keys).containsExactly("lint FAILED it broke " + "x".repeat(51))
        assertThat(stage.problems.values.single()).isEqualTo(stage.wall.getValue(0).size)
        assertThat(stage.wall.getValue(0).size).isAtMost(5)
        assertThat(fake.time.pauses).hasSize(stage.wall.getValue(0).size + 1)
    }

    @Test
    fun `warms up, checks each file alone and prints a row per session count`() {
        val fake = fake()

        val result =
            Load(fake.client)
                .test(fake.listing() + listOf("--sessions", "1,2", "--seconds", "0.1", "--warm-seconds", "0.1", "--alone-seconds", "0.1"))

        val lines = result.stdout.lines()
        assertThat(lines[0]).isEqualTo("Alone, median wall ms per file: 10, 10")
        assertThat(lines.subList(1, 5)).containsExactly("Alone, processor ms per check: 0, 0", "", HEADER, "|" + "---|".repeat(10)).inOrder()
        assertThat(lines[5]).isEqualTo("| 1 | 100.0 | 10 / 10 / 10 | 1.00 / 1.00 |  | 3 / 3 (2) | 3 / 3 (2) | 0.0 | 0.0% | 23 / 7 / 2 |")
        assertThat(lines[6]).startsWith("| 2 | ")
        assertThat(lines.drop(7))
            .containsExactly("", "Per analyzer: p50 / p90 ms from request to result, with the p50 inside the analyzer in parentheses.", "")
            .inOrder()
        assertThat(fake.started).isEqualTo(1)
    }

    @Test
    fun `lists non-OK checks under each row and skips warm-up and solo checks at zero duration`() {
        val fake = fake()
        fake.answer = { _, _ -> reply(analysis("detekt", "SKIPPED", note = "no config")) }

        val result =
            Load(fake.client)
                .test(fake.listing() + listOf("--sessions", "1", "--seconds", "0.1", "--warm-seconds", "0", "--alone-seconds", "0"))

        val lines = result.stdout.lines()
        assertThat(lines[0]).startsWith("| Sessions | Checks/s | ")
        assertThat(lines[2])
            .matches("\\| 1 \\| [\\d.]+ \\| \\d+ / \\d+ / \\d+ \\|  \\|  \\| 3 / 3 \\(2\\) \\| 0\\.0 \\| 0\\.0% \\| 23 / 7 / 2 \\|")
        assertThat(lines[3]).matches("<!-- [1-9]\\d* x detekt SKIPPED no config -->")
    }
}
