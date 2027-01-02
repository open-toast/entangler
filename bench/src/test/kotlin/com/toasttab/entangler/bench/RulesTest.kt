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
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

class RulesTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `shows each top rule's sample share and analyzer time and groups the rest in one row`() {
        val counts = linkedMapOf("ApiDetector" to 3, NO_OWNER to 5, "AnnotationHandler" to 1, "KaDiagnosticProviderKt" to 1)

        assertThat(rulesSection("lint", 40.4, counts, 2))
            .containsExactly(
                "### lint: 40 ms per check, 10 samples\n",
                "| Rule | Share | ms per check |",
                "|---|---|---|",
                "| (the analyzer itself) | 50.0% | 20.20 |",
                "| ApiDetector | 30.0% | 12.12 |",
                "| (2 more) | 20.0% | 8.08 |",
                "",
            )
            .inOrder()
        assertThat(rulesSection("lint", 40.0, counts, 20).subList(5, 7))
            .containsExactly("| (annotation checks) | 10.0% | 4.00 |", "| (compiler diagnostics, for the compile check) | 10.0% | 4.00 |")
            .inOrder()
        assertThat(rulesSection("lint", 40.0, counts, 20)).hasSize(8)
    }

    @Test
    fun `omits analyzers with no samples`() {
        assertThat(rulesSection("lint", 40.0, emptyMap(), 20)).isEmpty()
    }

    @Test
    fun `groups samples by each analyzer's entry frame`() {
        val stacks =
            listOf(
                listOf("a.Scheduler.run", "a.LintTool.analyze", "com.android.tools.lint.checks.ApiDetector.visit", "x.Resolver.resolve"),
                listOf("a.Scheduler.run", "a.LintTool.analyze", "com.example.MyDetector\$Handler.visit"),
                listOf("a.Scheduler.run", "a.DetektTool.analyze", "a.DetektTool.typed", "dev.detekt.rules.style.UnusedImport.visit"),
                listOf("a.Scheduler.run", "a.DetektTool.analyze", "a.DetektTool.typed", "a.KaDiagnosticProviderKt.diagnostics"),
                listOf("a.Scheduler.run", "a.DetektTool.analyze", "dev.detekt.rules.style.LongMethod.visit"),
                listOf("a.Scheduler.run", "a.SpotlessTool.analyze", "com.pinterest.ktlint.IndentationRule.visit"),
                listOf("a.Scheduler.run", "a.SpotlessTool.analyze", "com.diffplug.Formatter.apply"),
            )

        val split = PROFILED.associate { it.name to attribute(stacks.asSequence(), it.root, it.owners, it.without) }

        assertThat(split.keys).containsExactly("lint", "detekt-tr", "detekt", "spotless").inOrder()
        assertThat(split.getValue("lint")).containsExactly("ApiDetector", 1, "MyDetector", 1)
        assertThat(split.getValue("detekt-tr")).containsExactly("UnusedImport", 1, "KaDiagnosticProviderKt", 1)
        assertThat(split.getValue("detekt")).containsExactly("LongMethod", 1)
        assertThat(split.getValue("spotless")).containsExactly("IndentationRule", 1, NO_OWNER, 1)
    }

    @Test
    fun `profiles the worker during session checks and reports each analyzer with samples`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        fake.answer = { _, _ -> reply(analysis("lint"), analysis("detekt"), analysis("spotless")) }
        fake.runs = { command -> if ("samples" in command) Ran(0, LISTING, "") else machine(command) }
        val arguments =
            listOf(
                "--files",
                fake.home
                    .resolve(
                        "files.txt"
                    )
                    .toString(),
                "--sessions", "1", "--seconds", "0.1", "--warm-seconds", "0", "--rows", "1"
            )

        val result = Rules(fake.client, 0.1).test(listOf(worktree.toString()) + arguments + listOf("--name", "trial"))

        val lines = result.stdout.lines()
        assertThat(lines[0])
            .matches("1 sessions, 0 s, [\\d.]+ checks/s, wall p50 / p90 / p99 \\d+ / \\d+ / \\d+ ms, 3 samples on analysis threads")
        assertThat(lines.drop(1))
            .containsExactly(
                "",
                "### lint: 2 ms per check, 2 samples",
                "",
                "| Rule | Share | ms per check |",
                "|---|---|---|",
                "| ApiDetector | 50.0% | 1.00 |",
                "| (1 more) | 50.0% | 1.00 |",
                "",
                "### detekt: 2 ms per check, 1 samples",
                "",
                "| Rule | Share | ms per check |",
                "|---|---|---|",
                "| LongMethod | 100.0% | 2.00 |",
                "",
                "",
            )
            .inOrder()
        val profile = fake.home.resolve("bench/profile.sh").toString()
        assertThat(fake.ran.filter { it.first() == profile })
            .containsExactly(listOf(profile, "start", "trial"), listOf(profile, "stop", "trial"), listOf(profile, "samples", "trial"))
            .inOrder()
        assertThat(fake.ran.first()).isEqualTo(listOf(profile, "start", "trial"))
    }

    @Test
    fun `throws if profiling fails to start`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        fake.runs = { command -> if ("start" in command) Ran(1, "", "no worker") else machine(command) }

        val arguments = listOf(worktree.toString(), "--files", fake.home.resolve("files.txt").toString())

        val result = runCatching { Rules(fake.client, 0.1).test(arguments) }

        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(fake.checked).hasSize(1)
    }
}
