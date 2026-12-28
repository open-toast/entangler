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
import java.nio.file.Files
import java.nio.file.Path

private val LOCKLESS = listOf("git", "-C", "/checkout", "--no-optional-locks")

class GitTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    @Test
    fun `shows the median, fastest and slowest run in each row`() {
        assertThat(gitRow("status", listOf(3.0, 1.2, 2.6))).isEqualTo("| status | 3 | 1 | 3 |")
    }

    @Test
    fun `builds the worker's nine git commands using the branch's upstream and base`() {
        val commands = commands("refs/remotes/origin/main", "abc123", "HEAD:A.kt\n")

        assertThat(commands).hasSize(9)
        assertThat(commands.first()).isEqualTo(GitCommand("version, which is what starting git costs", listOf("--version")))
        assertThat(commands.single { it.input.isNotEmpty() }.words).containsExactly("cat-file", "--batch").inOrder()
        assertThat(commands.single { it.words.first() == "merge-base" }.words.last()).isEqualTo("refs/remotes/origin/main")
        assertThat(commands.single { it.words.first() == "diff" }.words.takeLast(2)).containsExactly("abc123", "HEAD").inOrder()
        assertThat(commands.last().words).containsAtLeast("build.gradle.kts", "buildSrc")
    }

    @Test
    fun `repeats commands without locks as requested and batches every tenth file of the first 200`() {
        val fake = fake()
        fake.runs = { command ->
            val printed =
                when {
                    "-z" in command && command[4] == "ls-files" && command.size == 6 -> List(300) {
                        "f$it"
                    }.joinToString("\u0000", postfix = "\u0000")

                    "symbolic-ref" in command -> "refs/remotes/origin/main\n"

                    "merge-base" in command -> "abc123\n"

                    else -> ""
                }
            Ran(0, printed, "")
        }

        val result = Git(fake.client).test(listOf("/checkout", "--rounds", "2", "--pause-ms", "0"))

        val lines = result.stdout.trimEnd().lines()
        assertThat(lines.take(2)).containsExactly("| Command | Median ms | Fastest ms | Slowest ms |", "|---|---|---|---|").inOrder()
        assertThat(lines).hasSize(11)
        assertThat(lines[2]).matches("\\| version, which is what starting git costs \\| \\d+ \\| \\d+ \\| \\d+ \\|")
        assertThat(lines.last()).startsWith("| the root build's logic files, once a minute | ")
        assertThat(fake.ran.map { it.take(4) }.toSet()).containsExactly(LOCKLESS)
        assertThat(
            fake.ran.count {
                it.drop(4) ==
                    listOf("status", "--porcelain=v2", "--branch", "--no-renames", "--untracked-files=normal", "-z")
            }
        ).isEqualTo(2)
        assertThat(fake.ran.count { it.drop(4) == listOf("merge-base", "HEAD", "refs/remotes/origin/main") }).isEqualTo(3)
        assertThat(
            fake.ran.count {
                it.drop(4) == listOf("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", "abc123", "HEAD")
            }
        ).isEqualTo(2)
        val batches = fake.ran.indices.filter { fake.ran[it].drop(4) == listOf("cat-file", "--batch") }.map { fake.inputs[it] }
        assertThat(batches).containsExactly(
            List(20) {
                "HEAD:f${it * 10}\n"
            }.joinToString(""),
            List(20) { "HEAD:f${it * 10}\n" }.joinToString("")
        )
    }
}
