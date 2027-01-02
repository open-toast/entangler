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

class CycleTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `shows each analyzer's median across files and for each file it checked`() {
        val inside =
            mapOf(
                "lint" to mapOf("B.kt" to listOf(10.0)),
                "detekt" to mapOf("B.kt" to listOf(5.0), "A.kt" to listOf(1.0, 3.4)),
                "buf" to emptyMap(),
            )

        assertThat(cycleTable(listOf("A.kt", "B.kt", "C.kt"), inside))
            .containsExactly(
                "| Analyzer | Median ms inside, all files | By file |",
                "|---|---|---|",
                "| detekt | 3.4 | 2, 5 |",
                "| lint | 10.0 | 10 |",
            )
            .inOrder()
    }

    @Test
    fun `cycles through the files until time runs out`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt")

        val result =
            Cycle(fake.client)
                .test(listOf(worktree.toString(), "--files", fake.home.resolve("files.txt").toString(), "--seconds", "0.2"))

        val lines = result.stdout.lines()
        assertThat(lines[0]).isEqualTo("20 checks in 0 s on 1 thread(s), wall p50 10 ms")
        assertThat(lines.drop(1))
            .containsExactly(
                "| Analyzer | Median ms inside, all files | By file |",
                "|---|---|---|",
                "| spotless | 2.0 | 2, 2 |",
                "| detekt | 2.0 | 2, 2 |",
                ""
            )
            .inOrder()
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.checked.take(4).map { it.first.substringAfterLast("/") }).containsExactly("A.kt", "B.kt", "A.kt", "B.kt").inOrder()
        assertThat(fake.checked.map { it.second }.toSet()).hasSize(fake.checked.size)
    }

    @Test
    fun `each thread starts on a different file`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt")
        fake.inStep(2, Duration.ofMillis(50), "// cycle ")

        val result =
            Cycle(fake.client)
                .test(listOf(worktree.toString(), "--files", fake.home.resolve("files.txt").toString(), "--seconds", "0.1", "--threads", "2"))

        assertThat(result.stdout).startsWith("4 checks in 0 s on 2 thread(s), wall p50 50 ms\n")
        assertThat(fake.checked.map { it.second }.filter { it.endsWith(" 1\n") }.map { it.lines().first() })
            .containsExactly("// A.kt", "// B.kt")
    }
}
