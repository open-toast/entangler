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

private val ARGUMENTS = listOf("probe/P.kt", "A.kt", "B.kt", "--rounds", "3", "--pause-ms", "0", "--skip", "1")

class BurstTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    @Test
    fun `shows each analyzer's response times, maximum response time and internal timings`() {
        assertThat(burstLine("detekt-tr", listOf(162.4, 100.0, 220.2), listOf(131.0, 216.0)))
            .isEqualTo("detekt-tr  request to result 162 / 220 (max 220), inside 174 / 216")
    }

    @Test
    fun `checks each file twice alone, then all together each round`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt", "probe/P.kt")

        val result = Burst(fake.client).test(listOf(worktree.toString()) + ARGUMENTS)

        val lines = result.stdout.lines()
        assertThat(lines[0]).matches("event of 2 files, ms p50 / p90: \\d+ / \\d+")
        assertThat(lines[1]).matches("probe elsewhere, ms p50 / p90: \\d+ / \\d+")
        assertThat(lines.drop(2))
            .containsExactly(
                "spotless   request to result 3 / 3 (max 3), inside 2 / 2",
                "detekt     request to result 3 / 3 (max 3), inside 2 / 2",
                "differences from alone: 0",
                "",
            ).inOrder()
        assertThat(
            fake.checked.take(6).map {
                it.first.substringAfterLast("/")
            }
        ).containsExactly("A.kt", "A.kt", "B.kt", "B.kt", "P.kt", "P.kt").inOrder()
        assertThat(fake.checked.drop(6)).hasSize(9)
        assertThat(fake.checked.map { it.second }.filter { it.startsWith("// A.kt\n") }.toSet()).hasSize(5)
    }

    @Test
    fun `counts differences from solo findings and shows the first four`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt", "probe/P.kt")
        fake.answer = { _, content -> reply(analysis("detekt", found = if ("burst" in content) """[{"rule": "Late"}]""" else "[]")) }

        val result = Burst(fake.client).test(listOf(worktree.toString()) + ARGUMENTS)

        val lines = result.stdout.trimEnd().lines()
        assertThat(lines).contains("differences from alone: 9")
        assertThat(
            lines.takeLast(4).map {
                it.substringBefore(":")
            }
        ).containsExactly("   round 0, A.kt", "   round 0, B.kt", "   round 0, P.kt", "   round 1, A.kt").inOrder()
        assertThat(lines.last()).contains("Late")
    }
}
