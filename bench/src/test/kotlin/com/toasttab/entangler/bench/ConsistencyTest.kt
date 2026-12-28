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
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

private fun FakeWorker.consistency(vararg more: String) =
    Consistency(
        client
    ).test(listOf(files("A.kt", "b/B.kt").toString(), "--files", home.resolve("files.txt").toString(), "--seconds", "0.2") + more)

class ConsistencyTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    @Test
    fun `counts files, findings and non-OK analyses in the reference run`() {
        val reference =
            listOf(
                mapOf("detekt" to Verdict("OK", listOf(JsonPrimitive(1), JsonPrimitive(2))), "lint" to Verdict("SKIPPED", emptyList())),
                mapOf("detekt" to Verdict("OK", emptyList())),
            )

        assertThat(referenceLine(reference, 3))
            .isEqualTo("reference: 2 files, 1 with findings, 2 findings, 1 analyses not OK, 3 files differ between two runs alone")
    }

    @Test
    fun `exits with 0 when results match the solo checks`() {
        val fake = fake()

        val result = fake.consistency("--threads", "2")

        val lines = result.stdout.lines()
        assertThat(
            lines[0]
        ).isEqualTo("reference: 2 files, 0 with findings, 0 findings, 0 analyses not OK, 0 files differ between two runs alone")
        assertThat(lines[1]).matches("concurrent: 2 threads, [1-9]\\d* checks, [1-9]\\d* analyses, 0 differences")
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.checked.map { it.second }.toSet()).hasSize(fake.checked.size)
        assertThat(fake.checked.first().second).matches("// A.kt\n\n// consistency [0-9a-f]{16}\n")
    }

    @Test
    fun `shows results that differ under load and exits with 1`() {
        val fake = fake()
        val calls = AtomicInteger()
        fake.answer = { _, _ -> reply(analysis("detekt", found = if (calls.incrementAndGet() > 4) """[{"rule": "Late"}]""" else "[]")) }

        val result = fake.consistency("--threads", "1")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stdout).containsMatch("concurrent: 1 threads, \\d+ checks, \\d+ analyses, [1-9]\\d* differences")
        assertThat(
            result.stdout
        ).containsMatch(" {2}(A.kt|b/B.kt) detekt\n {4}alone: {6}Verdict\\(outcome=OK, found=\\[]\\)\n {4}concurrent: Verdict.*Late")
        assertThat(result.stdout.lines().count { it.startsWith("    alone:") }).isAtMost(10)
    }

    @Test
    fun `skips files with inconsistent solo checks and exits with 1`() {
        val fake = fake()
        val calls = AtomicInteger()
        fake.answer = { path, _ -> reply(analysis("detekt", found = if (path.endsWith("A.kt")) "[${calls.incrementAndGet()}]" else "[]")) }

        val result = fake.consistency()

        assertThat(
            result.stdout
        ).startsWith("reference: 1 files, 0 with findings, 0 findings, 0 analyses not OK, 1 files differ between two runs alone\n")
        assertThat(result.statusCode).isEqualTo(1)
    }

    @Test
    fun `lists each non-OK analysis with its note`() {
        val fake = fake()
        fake.answer = { _, _ -> reply(analysis("lint", "SKIPPED", note = "no lint model"), analysis("detekt")) }

        val result = fake.consistency()

        assertThat(result.stdout.lines().take(3))
            .containsExactly(
                "reference: 2 files, 0 with findings, 0 findings, 2 analyses not OK, 0 files differ between two runs alone",
                "  not OK: A.kt lint: SKIPPED no lint model",
                "  not OK: b/B.kt lint: SKIPPED no lint model",
            ).inOrder()
        assertThat(result.statusCode).isEqualTo(0)
    }
}
