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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

class ProjectFileTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(name: String = "evals"): Path =
        given.toRealPath().resolve(name).createDirectories()

    @Test
    fun `defaults to the project file's directory unless overridden`() {
        val directory = temporary()
        val project = project(directory, "")

        assertThat(project.base).isEqualTo("abc")
        assertThat(project.variable).isEqualTo(directory.resolve("var"))
        assertThat(project.results).isEqualTo(directory.resolve("var/results.jsonl"))
        assertThat(project.grades).isEqualTo(directory.resolve("var/grades.jsonl"))
        assertThat(project.runs).isEqualTo(directory.resolve("var/runs"))
        assertThat(project.closing).isEqualTo("\n\nClose.")
        assertThat(project.tasks.map { it.id }).containsExactly("a", "b").inOrder()
        assertThat(project(temporary("overridden"), ", \"var\": \"~/out\"").variable.toString()).endsWith("/out")
    }

    @Test
    fun `reads project settings, streams and flags and uses defaults for missing fields`() {
        val directory = temporary()
        val project = project(directory, """, "cap": 50, "timeout": 600, "flags": [{"pattern": "rm -rf", "note": "deletes"}]""")
        val streams =
            listOf(
                Stream(name = "one", worktree = "$directory/one", harness = "claude", model = "claude-m", gradleHome = "gradle/home-1"),
                Stream(name = "two", worktree = "$directory/two", harness = "codex", model = "openai.gpt-6.1-sol", command = "/opt/codex"),
            )

        assertThat(project.settings)
            .isEqualTo(
                ProjectSettings(
                    base = "abc",
                    tasks = "tasks.json",
                    closing = "Close.",
                    streams = streams,
                    checks = mapOf("unit_tests" to "{module}:test", "lint" to "{module}:lint"),
                    dependencyCache = "gradle/ro",
                    cap = 50.0,
                    timeout = 600.0,
                    flags = listOf(Flag("rm -rf", "deletes")),
                )
            )
        assertThat(project.settings.variable).isEqualTo("var")
        assertThat(project.settings.goal).isTrue()
        assertThat(project.settings.codexFullAccess).isTrue()
    }

    @Test
    fun `omitted task fields leave kind, modules, paths and patterns empty`() {
        val project = project(temporary(), "")

        assertThat(project.tasks[1]).isEqualTo(Task(id = "b", level = "heavy", prompt = "Do B."))
    }

    @Test
    fun `resolves paths relative to the project file and expands tilde to home`() {
        val directory = temporary()
        val project = project(directory, "")

        assertThat(project.path("gradle/ro")).isEqualTo(directory.resolve("gradle/ro"))
        assertThat(project.path("~/x")).isEqualTo(directory.resolve("x"))
        assertThat(project.path("/opt/x").toString()).isEqualTo("/opt/x")
    }

    @Test
    fun `looks up streams by name and preserves file order and checkouts`() {
        val directory = temporary()
        val project = project(directory, "")

        assertThat(project.streams.keys).containsExactly("one", "two").inOrder()
        assertThat(project.worktree(project.stream("two"))).isEqualTo(directory.resolve("two"))
        assertThat(assertThrows<PrintMessage> { project.stream("three") }).hasMessageThat().endsWith("has no stream named three")
    }

    @Test
    fun `points Gradle at the stream's own home and the shared cache when configured`() {
        val directory = temporary()
        val project = project(directory, "")

        assertThat(project.gradle(project.stream("one"))).containsExactly(
            "GRADLE_USER_HOME",
            directory.resolve("gradle/home-1").toString(),
            "GRADLE_RO_DEP_CACHE",
            directory.resolve("gradle/ro").toString(),
        )
        assertThat(project.gradle(project.stream("two"))).isEmpty()
        assertThat(project.gradleHomes()).containsExactly(directory.resolve("gradle/home-1"))
    }

    @Test
    fun `runs the project's Gradle tasks for each module in the task`() {
        val project = project(temporary(), "")

        assertThat(project.checks(project.tasks[0]))
            .containsExactly(
                "unit_tests" to listOf(":m:test", ":n:test"),
                "lint" to listOf(":m:lint", ":n:lint")
            )
            .inOrder()
        assertThat(project.checks(project.tasks[1]))
            .containsExactly("unit_tests" to emptyList<String>(), "lint" to emptyList<String>())
            .inOrder()
    }

    @Test
    fun `adds caller compilation for the task's caller modules when configured`() {
        val project = project(temporary(), ", \"callers_compile\": \"{module}:compileKotlin\"")

        assertThat(project.checks(project.tasks[0]).last()).isEqualTo("callers_compile" to listOf(":c:compileKotlin"))
        assertThat(project.checks(project.tasks[1]).last()).isEqualTo("callers_compile" to emptyList<String>())
    }

    @Test
    fun `rejects an incomplete project file and names the file and missing fields`() {
        val file = temporary().file("project.json", """{"base": "abc", "closing": "Close."}""")

        val refused = assertThrows<PrintMessage> { ProjectFile(file, "/home") }

        assertThat(refused).hasMessageThat().startsWith("$file: ")
        assertThat(refused).hasMessageThat().contains("tasks")
    }

    @Test
    fun `uses the project's goal and cap with the stream's executable`() {
        val usual = project(temporary(), "")
        val changed = project(temporary("changed"), ", \"goal\": false, \"session_cap\": 7.5")

        assertThat(usual.harness(usual.stream("one"))).isEqualTo(Harness("claude", null, true, "40"))
        assertThat(usual.harness(usual.stream("two"))).isEqualTo(Harness("codex", "/opt/codex", true, "40"))
        assertThat(changed.harness(changed.stream("one"))).isEqualTo(Harness("claude", null, false, "7.5"))
    }
}
