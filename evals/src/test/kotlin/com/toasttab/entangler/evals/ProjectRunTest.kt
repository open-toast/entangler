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

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.texts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText

private const val PASSED = "{\"passes\":true,\"seconds\":2.0,\"failed\":[],\"note\":\"\"}"
private const val RUN = "a-claude-claude_m-on-$NOW"

private fun machine(directory: Path): FakeMachine {
    val machine = FakeMachine(directory.toString())
    machine.answer = {
        when {
            "status" in it -> Ran(0, " M src/main/A.kt\n?? src/test/NewTest.kt\n", "")
            "diff" in it -> Ran(0, "diff --git a/src/main/A.kt b/src/main/A.kt\n+val x = 1\n", "")
            else -> Ran(0, "", "")
        }
    }
    machine.ended = Ended(events(CLAUDE_EVENTS), 61.26, 0, "")
    return machine
}

private fun changed(directory: Path) {
    directory.file("one/src/main/A.kt", "val x = 1\n")
    directory.file("one/src/test/NewTest.kt", "    @Test\n    fun a() {}\n    @ParameterizedTest\n    fun b() {}\n    @Testing\n")
    directory.file("one/src/test/notes.md", "@Test")
}

class ProjectRunTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        Files.createTempDirectory(given.toRealPath(), "evals")

    @Test
    fun `gives Codex full access unless the project overrides it`() {
        val directory = temporary()
        val machine = machine(directory)
        machine.tick = 1
        directory.file(".codex/config.toml", "")
        directory.file(".codex/auth.json", "{}")
        val start = listOf("/opt/codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s")
        val end = listOf("-C", "$directory/two", "Do B.\n\nClose.")
        val roots = listOf(".gradle", ".android", ".kotlin").joinToString(", ", "[", "]") { "\"$directory/$it\"" }

        for (more in listOf("", ", \"codex_full_access\": false")) {
            val project = project(directory, more)
            val words = listOf("project", "run", "--project", project.file.toString(), "--stream", "two", "--tasks", "b", "--arms", "off")
            assertThat(evals(machine, places(directory)).test(words + "--defer-grading").stderr).isEmpty()
        }

        assertThat(machine.sessions[0].words)
            .containsExactlyElementsIn(start + listOf("danger-full-access", "-m", "openai.gpt-6.1-sol") + end)
            .inOrder()
        assertThat(machine.sessions[1].words)
            .containsExactlyElementsIn(
                start + listOf("workspace-write", "-m", "openai.gpt-6.1-sol", "-c", "sandbox_workspace_write.network_access=true", "-c") +
                    "sandbox_workspace_write.writable_roots=$roots" + end
            ).inOrder()
    }

    @Test
    fun `restores the checkout with git reset and git clean`() {
        val machine = FakeMachine("/home/dev")

        reset(machine, Path.of("/work/wt"), "abc")

        assertThat(machine.ran).containsExactly(
            listOf("git", "-C", "/work/wt", "reset", "--quiet", "--hard", "abc"),
            listOf("git", "-C", "/work/wt", "clean", "--quiet", "-fd"),
        ).inOrder()
    }

    @Test
    fun `counts Kotlin and Java tests under the task's paths`() {
        val directory = temporary()
        val project = project(directory, "")
        changed(directory)
        directory.file("one/src/test/deep/OldTest.java", "  @Test\n  void a() {}\n")

        assertThat(tests(directory.resolve("one"), project.tasks[0])).isEqualTo(3)
        assertThat(tests(directory.resolve("two"), project.tasks[0])).isEqualTo(0)
        assertThat(tests(directory.resolve("one"), project.tasks[1])).isEqualTo(0)
    }

    @Test
    fun `accepts changes with required text present, forbidden text absent and specified files deleted`() {
        val directory = temporary()
        val project = project(directory, "")
        changed(directory)

        assertThat(shape(directory.resolve("one"), project.tasks[0]))
            .isEqualTo(json("""{"shape_passes": true, "shape_note": {"missing": [], "present": [], "kept": []}}"""))
        assertThat(shape(directory.resolve("one"), project.tasks[1]).has("shape_passes")).isTrue()
    }

    @Test
    fun `reports missing text, forbidden text and files that should have been deleted`() {
        val directory = temporary()
        val project = project(directory, "")
        directory.file("one/src/main/A.kt", "import rx.Single\n")
        directory.file("one/gone.txt", "")

        assertThat(shape(directory.resolve("one"), project.tasks[0]))
            .isEqualTo(json("""{"shape_passes": false, "shape_note": {"missing": ["val x"], "present": ["rx"], "kept": ["gone.txt"]}}"""))
    }

    @Test
    fun `grades shape, tests and all project checks and retries checks that fail immediately`() {
        val directory = temporary()
        val project = project(directory, ", \"callers_compile\": \"{module}:compileKotlin\"")
        val machine = machine(directory)
        changed(directory)
        machine.outcome =
            { if (":m:lint" in it) Outcome(1, "x".repeat(1600) + "Execution failed for task ':m:lint'.", 0.5) else Outcome(0, "", 7.06) }

        val graded = grade(machine, project, directory.resolve("one"), mapOf("A" to "1"), project.tasks[0], 1)

        assertThat(
            graded.keys
        ).containsExactly("shape_passes", "shape_note", "tests_before", "tests_after", "files_changed", "checks", "passes").inOrder()
        assertThat(graded.number("tests_before")).isEqualTo(1.0)
        assertThat(graded.number("tests_after")).isEqualTo(2.0)
        assertThat(graded.number("files_changed")).isEqualTo(2.0)
        assertThat(graded.has("passes")).isFalse()
        assertThat(graded.child("checks").keys).containsExactly("unit_tests", "lint", "callers_compile").inOrder()
        assertThat(graded.child("checks").child("unit_tests")).isEqualTo(json("""{"passes": true, "seconds": 7.1, "failed": [], "note": ""}"""))
        assertThat(graded.child("checks").child("lint").need("note")).hasLength(1500)
        assertThat(graded.child("checks").child("lint").texts("failed")).containsExactly(":m:lint")
        assertThat(machine.timed).containsExactly(
            listOf("./gradlew", "--console=plain", "-q", "--continue", "--no-watch-fs", ":m:test", ":n:test"),
            listOf("./gradlew", "--console=plain", "-q", "--continue", "--no-watch-fs", ":m:lint", ":n:lint"),
            listOf("./gradlew", "--console=plain", "-q", "--continue", "--no-watch-fs", ":m:lint", ":n:lint"),
            listOf("./gradlew", "--console=plain", "-q", "--continue", "--no-watch-fs", ":c:compileKotlin"),
        ).inOrder()
        assertThat(machine.pauses).containsExactly(Duration.ofSeconds(20))
        assertThat(failing(graded)).containsExactly("lint")
    }

    @Test
    fun `skips checks and grades only shape for tasks without modules`() {
        val directory = temporary()
        val machine = machine(directory)

        val graded = grade(machine, project(directory, ""), directory.resolve("one"), emptyMap(), project(directory, "").tasks[1], 0)

        assertThat(machine.timed).isEmpty()
        assertThat(graded.has("passes")).isTrue()
        assertThat(failing(graded)).isEmpty()
        assertThat(failing(json("""{"shape_passes": false, "checks": {"lint": {"passes": false}, "unit_tests": {"passes": true}}}""")))
            .containsExactly("lint", "shape")
            .inOrder()
    }

    @Test
    fun `runs in the stream's checkout with pushes blocked and saves the change for later grading`() {
        val directory = temporary()
        val project = project(directory, ", \"timeout\": 120, \"withheld_environment\": [\"HOME\"]")
        val machine = machine(directory)
        val places = places(directory)
        changed(directory)

        val words =
            listOf("project", "run", "--project", project.file.toString(), "--stream", "one", "--tasks", "a", "--arms", "on", "--defer-grading")
        val result = evals(machine, places).test(words)

        val run = project.runs.resolve(RUN)
        val row = records(project.results).single()
        assertThat(result.stderr).isEmpty()
        assertThat(result.stdout).isEqualTo("${RUN.padEnd(70)}     61 s     \$1.25  gradle 1 runs 3 s  to grade\n")
        assertThat(row).isEqualTo(
            json(
                """
                {"run": "$RUN", "stream": "one", "task": "a", "level": "easy", "kind": "k", "harness": "claude", "model": "claude-m", "arm": "on",
                 "seconds": 61.3, "cost_usd": 1.25, "tokens": {"input": 6, "cached_input": 7, "cache_write": 11, "output": 15}, "turns": 7,
                 "shell_commands": 2, "gradle_runs": 1, "gradle_seconds": 3.2, "gradle_commands": ["./gradlew check"], "exit": 0, "errors": "",
                 "ran": true, "deferred": true, "tests_before": 2, "entangler": {"hooks": 0, "hook_seconds": 0.0, "analyses": 0,
                 "analyses_cached": 0, "analysis_seconds": 0.0, "findings_told": 0, "stops_held": 0}}
                """
            )
        )
        val session = machine.sessions.single()
        assertThat(session.words.take(3)).containsExactly("claude", "-p", "/goal Do A.\n\nClose.").inOrder()
        assertThat(session.words.drop(3))
            .containsExactly(
                "--strict-mcp-config", "--model", "claude-m", "--allowedTools", "Bash,Read,Edit,Write,MultiEdit,Glob,Grep,Skill,Agent,TodoWrite",
                "--output-format", "stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd", "40",
            ).inOrder()
        assertThat(session.directory).isEqualTo(directory.resolve("one"))
        assertThat(session.limit).isEqualTo(Duration.ofSeconds(120))
        assertThat(session.environment).containsAtLeast(
            "GIT_CONFIG_COUNT", "1",
            "GIT_CONFIG_KEY_0", "remote.origin.pushurl",
            "GIT_CONFIG_VALUE_0", "/dev/null/pushing-is-off-in-evals",
            "GH_CONFIG_DIR", run.resolve("gh").toString(),
            "GRADLE_USER_HOME", directory.resolve("gradle/home-1").toString(),
            "GRADLE_RO_DEP_CACHE", directory.resolve("gradle/ro").toString(),
            "CLAUDE_CONFIG_DIR", run.resolve("home").toString(),
        )
        assertThat(session.environment.keys).containsNoneOf("GH_TOKEN", "HOME")
        assertThat(run.resolve("change.diff").readText()).isEqualTo("diff --git a/src/main/A.kt b/src/main/A.kt\n+val x = 1\n")
        assertThat(run.resolve("gh").exists()).isTrue()
        assertThat(records(run.resolve("transcript.jsonl"))).hasSize(8)
        assertThat(machine.ran.filter { "add" in it || "diff" in it }.map { it.drop(3) })
            .containsExactly(listOf("add", "--all", "--intent-to-add"), listOf("diff", "--binary", "abc"))
            .inOrder()
        assertThat(machine.ran.last()).containsExactly("git", "-C", directory.resolve("one").toString(), "clean", "--quiet", "-fd").inOrder()
        assertThat(machine.timed).isEmpty()
    }

    @Test
    fun `grades both arms immediately unless deferred and reports failures`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = machine(directory)
        changed(directory)
        directory.file("one/gone.txt", "")
        machine.outcome = { Outcome(if (":m:lint" in it) 1 else 0, "", 9.0) }

        val result = evals(
            machine,
            places(directory)
        ).test(listOf("project", "run", "--project", project.file.toString(), "--stream", "one", "--tasks", "a"))

        assertThat(
            result.stdout.lines().map {
                it.substringAfter("gradle 1 runs 3 s  ")
            }
        ).containsExactly("FAILS lint,shape", "FAILS lint,shape", "").inOrder()
        assertThat(records(project.results).map { it.need("arm") }).containsExactly("off", "on").inOrder()
        assertThat(records(project.results).map { it.has("deferred") || it.has("passes") }.toSet()).containsExactly(false)
        assertThat(records(project.results).first()["entangler"].toString()).isEqualTo("null")
        assertThat(records(project.results).first().child("checks").keys).containsExactly("unit_tests", "lint")
    }

    @Test
    fun `stops at the cap or if the harness used a different home`() {
        val directory = temporary()
        val project = project(directory, ", \"cap\": 2")
        val machine = machine(directory)
        val words = listOf("project", "run", "--project", project.file.toString(), "--stream", "one", "--defer-grading")
        machine.touches = false

        val untouched = evals(machine, places(directory)).test(words)
        directory.file("var/results.jsonl", "{\"cost_usd\": 2.0}\n")
        val capped = evals(machine, places(directory)).test(words)

        assertThat(
            untouched.stderr
        ).startsWith("the harness left the home it was given untouched, so it ran in another: name its own executable as the stream's command")
        assertThat(capped.stderr).isEqualTo("stopped: $2.00 is already spent, and the cap is $2.00\n")
        assertThat(machine.sessions).hasSize(1)
    }

    @Test
    fun `grade-only grades each task at the project commit and prints each check`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = machine(directory)
        machine.outcome = { Outcome(0, "", 2.0) }

        val result = evals(
            machine,
            places(directory)
        ).test(listOf("project", "run", "--project", project.file.toString(), "--stream", "one", "--grade-only"))

        assertThat(result.stdout).isEqualTo(
            "a {\"unit_tests\":$PASSED,\"lint\":$PASSED}\nb {}\n"
        )
        assertThat(machine.sessions).isEmpty()
        assertThat(project.results.exists()).isFalse()
    }

    @Test
    fun `applies and grades each saved change once and fails changes that do not apply`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = machine(directory)
        val printed = mutableListOf<String>()
        val rows =
            listOf("""{"run": "a-1", "stream": "one", "task": "a", "deferred": true, "tests_before": 1}""")
                .plus("""{"run": "b-2", "stream": "one", "task": "b", "deferred": true, "tests_before": 0}""")
                .plus("""{"run": "b-3", "stream": "two", "task": "b", "deferred": true, "tests_before": 0}""")
                .plus("""{"run": "b-4", "stream": "one", "task": "b", "tests_before": 0}""")
                .plus("""{"run": "b-5", "stream": "one", "task": "b", "deferred": true, "tests_before": 0}""")
        directory.file("var/results.jsonl", rows.joinToString("\n"))
        directory.file("var/grades.jsonl", "{\"run\": \"b-5\"}\n")
        directory.file("var/runs/a-1/change.diff", "diff --git a/x b/x\n")
        directory.file("var/runs/b-2/change.diff", "\n")
        machine.answer = { if ("apply" in it) Ran(1, "", "does not apply") else Ran(0, "", "") }

        gradePending(machine, project, project.stream("one"), directory.resolve("one"), emptyMap(), printed::add)

        assertThat(records(project.grades).drop(1)).containsExactly(
            json("""{"passes": false, "apply_error": "does not apply", "checks": {}, "shape_passes": false, "run": "a-1"}"""),
            json(
                """{"shape_passes": true, "shape_note": {"missing": [], "present": [], "kept": []}, "tests_before": 0, "tests_after": 0, "files_changed": 0, "checks": {}, "passes": true, "run": "b-2"}"""
            ),
        ).inOrder()
        assertThat(printed).containsExactly("graded ${"a-1".padEnd(70)} FAILS shape", "graded ${"b-2".padEnd(70)} passes").inOrder()
        assertThat(machine.ran.filter { "apply" in it }.map { it.drop(3) }).containsExactly(
            listOf("apply", "--binary", "--whitespace=nowarn", directory.resolve("var/runs/a-1/change.diff").toString()),
            listOf("apply", "--binary", "--whitespace=nowarn", directory.resolve("var/runs/b-2/change.diff").toString()),
        )
        assertThat(machine.ran.last()).contains("clean")
    }

    @Test
    fun `grades pending changes for the selected stream`() {
        val directory = temporary()
        val project = project(directory, "")
        directory.file("var/results.jsonl", """{"run": "b-2", "stream": "two", "task": "b", "deferred": true, "tests_before": 0}""")
        directory.file("var/runs/b-2/change.diff", "")

        val result = evals(
            machine(directory),
            places(directory)
        ).test(listOf("project", "run", "--project", project.file.toString(), "--stream", "two", "--grade-pending"))

        assertThat(result.stdout).isEqualTo("graded ${"b-2".padEnd(70)} passes\n")
        assertThat(
            evals(
                machine(directory),
                places(directory)
            ).test(listOf("project", "run", "--project", project.file.toString(), "--stream", "none")).stderr
        )
            .endsWith("has no stream named none\n")
    }
}
