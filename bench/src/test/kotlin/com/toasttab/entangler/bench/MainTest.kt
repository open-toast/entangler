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
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class MainTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `registers a command for each benchmark`() {
        val result = bench(fake().client) { emptySequence() }.test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        val commands =
            Regex("^ {2}([a-z-]+) ", RegexOption.MULTILINE)
                .findAll(result.stdout.substringAfter("Commands:"))
                .map { it.groupValues[1] }
                .toList()
        assertThat(commands)
            .containsExactly(
                "analyzers",
                "burst",
                "consistency",
                "coverage",
                "cycle",
                "git",
                "hooks",
                "idle",
                "jfr-owners",
                "jfr-tree",
                "load",
                "locks",
                "rules",
                "threads",
            )
            .inOrder()
    }

    @Test
    fun `passes input lines to the command`() {
        val result = bench(fake().client) { LISTING.lineSequence() }.test(listOf("jfr-owners", "main", "Main", "example"))

        assertThat(result.stdout).isEqualTo("samples under Main: 1\n100.0%  (none)\n")
    }

    @Test
    fun `the program reads lines from stdin`() {
        val java = ProcessHandle.current().info().command().orElse("java")
        val program = listOf("-classpath", System.getProperty("java.class.path"), "com.toasttab.entangler.bench.MainKt")
        val command =
            listOf(java) + ManagementFactory.getRuntimeMXBean().inputArguments + program + listOf("jfr-owners", "main", "Main", "example")
        val listing = temporary.resolve("listing").also { it.writeText(LISTING) }

        val process = ProcessBuilder(command).redirectInput(listing.toFile()).redirectErrorStream(true).start()
        val printed = process.inputStream.readAllBytes().decodeToString()

        assertThat(printed).isEqualTo("samples under Main: 1\n100.0%  (none)\n")
        assertThat(process.waitFor()).isEqualTo(0)
    }
}
