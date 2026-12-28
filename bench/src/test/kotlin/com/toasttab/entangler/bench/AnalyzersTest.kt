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
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private val KOTLIN = Kind("todo", ".kt")
private const val HEADER = "| Project, kind of file | Analyzer | First check | Response time (p50 / p90) |\n|---|---|---|---|\n"

private fun Path.file(name: String): Path =
    resolve(name).also { it.parent.createDirectories() }.also { it.writeText("content\n") }

class AnalyzersTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    private fun project(): Path =
        Files.createTempDirectory(temporary.toRealPath(), "analyzers").resolve("project").also { it.resolve(".git").createDirectories() }

    @Test
    fun `uses the nearest ancestor with a git directory as the repository root`() {
        val project = project()

        assertThat(repository(project.file("app/src/A.kt"))).isEqualTo("project")
        assertThat(repository(project.file("A.kt"))).isEqualTo("project")
        assertThat(repository(Path.of("/nowhere/at/all/A.kt"))).isEmpty()
    }

    @Test
    fun `lists response times in table order with one row per analyzer`() {
        val first = mapOf(Series(KOTLIN, "lint") to listOf(556.4), Series(KOTLIN, "spotless") to listOf(13.0, 15.0))
        val responses =
            mapOf(
                Series(KOTLIN, "lint") to listOf(65.84, 70.0, 129.7),
                Series(KOTLIN, "spotless") to listOf(20.3),
                Series(Kind("x", ".kt"), "lint") to listOf(1.0)
            )

        assertThat(analyzerTable(mapOf(KOTLIN to 12), first, responses))
            .containsExactly(
                "| Project, kind of file | Analyzer | First check | Response time (p50 / p90) |",
                "|---|---|---|---|",
                "| todo `.kt`, 12 files | spotless | 14 ms | 20.3 / 20.3 ms |",
                "| todo `.kt`, 12 files | lint | 556 ms | 70.0 / 129.7 ms |",
            )
            .inOrder()
    }

    @Test
    fun `reports 0 ms for an analyzer with no first check`() {
        assertThat(analyzerTable(mapOf(KOTLIN to 1), emptyMap(), mapOf(Series(KOTLIN, "detekt") to listOf(2.0))).last())
            .isEqualTo("| todo `.kt`, 1 files | detekt | 0 ms | 2.0 / 2.0 ms |")
    }

    @Test
    fun `checks each file once, warms up, then pauses between checks, changing content each time`() {
        val fake = fake()
        val project = project()
        val kotlin = project.file("src/A.kt")
        val toml = project.file("libs.versions.toml")

        val result =
            Analyzers(fake.client)
                .test(listOf(kotlin.toString(), toml.toString(), "--warm-up", "1", "--paused", "2", "--pause-ms", "0"))

        assertThat(result.stdout).isEqualTo(
            HEADER +
                "| project `.kt`, 1 files | spotless | 2 ms | 2.0 / 2.0 ms |\n| project `.kt`, 1 files | detekt | 2 ms | 2.0 / 2.0 ms |\n" +
                "| project `.toml`, 1 files | spotless | 2 ms | 2.0 / 2.0 ms |\n| project `.toml`, 1 files | detekt | 2 ms | 2.0 / 2.0 ms |\n"
        )
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.checked.map { it.first })
            .containsExactly(*listOf(kotlin, toml, kotlin, toml, kotlin, kotlin, toml, toml).map { it.toString() }.toTypedArray())
            .inOrder()
        assertThat(fake.checked.map { it.second }.toSet()).hasSize(8)
        assertThat(fake.checked.first().second).matches("content\n\n// bench \\d+ 1\n")
        assertThat(fake.checked[1].second).matches("content\n\n# bench \\d+ 2\n")
    }

    @Test
    fun `uses the label instead of the repository name in each row`() {
        val result =
            Analyzers(fake().client)
                .test(
                    listOf(project().file("A.kt").toString(), "--label", "Small project", "--warm-up", "0", "--paused", "1", "--pause-ms", "0")
                )

        assertThat(result.stdout).contains("| Small project `.kt`, 1 files | detekt | 2 ms | 2.0 / 2.0 ms |")
    }

    @Test
    fun `counts cached or non-OK results but skips their timings`() {
        val fake = fake()
        fake.answer = { _, _ -> reply(analysis("detekt", cached = true), analysis("lint", "SKIPPED")) }

        val result = Analyzers(fake.client).test(listOf(project().file("A.kt").toString(), "--warm-up", "1", "--paused", "1", "--pause-ms", "0"))

        assertThat(result.stdout).isEqualTo("$HEADER\n6 analyses were not a fresh OK\n")
        assertThat(result.stderr.trim().lines()).hasSize(5)
        assertThat(result.stderr).startsWith("unexpected: ")
    }
}
