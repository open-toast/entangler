package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.child
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

private const val STATUS =
    " M core/src/test/kotlin/OldTest.kt\n?? core/src/test/kotlin/NewTest.kt\n" + "?? core/src/main/kotlin/New.kt\n?? notes.md\n"
private const val CHECKED = "/repo/New.kt\n  detekt OK 3 ms\n    3:1 SomeRule: a finding\n    9:14 Other: another\n  lint OK\n"
private const val PROMPT = "Rename it.\n\nWrite unit tests for what you add. The work is done when `./gradlew check` passes."
private const val RUN = "rename-claude-m_x-on-$NOW"

private fun answers(command: List<String>): Ran =
    when {
        "status" in command -> Ran(0, STATUS, "")
        "ls-files" in command -> Ran(0, if (command.last().endsWith("OldTest.kt")) command.last() else "", "")
        "show" in command -> Ran(0, "class OldTest {\n    @Test\n    fun old() {}\n}\n", "")
        "check" in command -> Ran(0, CHECKED, "")
        else -> Ran(0, "", "")
    }

private fun machine(home: Path): FakeMachine {
    val machine = FakeMachine(home.toString())
    machine.answer = ::answers
    machine.outcome = { if ("--continue" in it) Outcome(1, "Execution failed for task ':app:detekt'.\nmore", 12.34) else Outcome(0, "", 1.0) }
    machine.ended = Ended(events(CLAUDE_EVENTS), 61.26, 0, "noise")
    return machine
}

class RunTest {
    @Test
    fun `runs in a template copy with a fresh home, then grades, records and prints the session`() {
        val home = temporary()
        val places = places(home)
        val machine = machine(home)
        home.file(".entangler/var/log/events.jsonl", "{\"session\": \"s\", \"micros\": 2000000, \"told\": [1]}\n{\"id\": \"OTHER\"}\n")
        home.file("checkout/evals/var/runs/$RUN/repo/core/src/test/kotlin/NewTest.kt", "    @Test\n    fun a() {}\n    @Test\n    fun b() {}\n")
        home.file("checkout/evals/var/runs/$RUN/repo/core/src/test/kotlin/OldTest.kt", "    @Test\n    fun a() {}\n    @Tester\n")
        home.file("checkout/evals/var/runs/$RUN/repo/app/build/output", "")

        val result = evals(machine, places).test(listOf("run", "--harness", "claude", "--model", "m-x", "--arms", "on", "--timeout", "90"))

        val directory = places.runs.resolve(RUN)
        val row = records(places.results).single()
        assertThat(result.stderr).isEmpty()
        assertThat(result.stdout).isEqualTo("${RUN.padEnd(52)}     61 s     \$1.25  check FAIL accepted True  gradle 1 runs 3 s\n")
        assertThat(row).isEqualTo(
            json(
                """
                {"run": "$RUN", "task": "rename", "level": "easy", "harness": "claude", "model": "m-x", "arm": "on", "seconds": 61.3, "cost_usd": 1.25,
                 "tokens": {"input": 6, "cached_input": 7, "cache_write": 11, "output": 15}, "turns": 7, "shell_commands": 2, "gradle_runs": 1,
                 "gradle_seconds": 3.2, "exit": 0, "errors": "", "ran": true, "check_passes": false, "check_seconds": 12.3,
                 "check_failed_tasks": [":app:detekt"], "accepted": true, "acceptance_note": "", "files_changed": 3, "tests_added": 2,
                 "entangler_findings": 2, "entangler": {"hooks": 1, "hook_seconds": 2.0, "analyses": 0, "analyses_cached": 0,
                 "analysis_seconds": 0.0, "findings_told": 1, "stops_held": 0}}
                """
            )
        )
        assertThat(row.keys.take(6)).containsExactly("run", "task", "level", "harness", "model", "arm").inOrder()
        assertThat(machine.ran.take(3)).containsExactly(
            listOf("cp", "-R", places.template.toString(), directory.resolve("repo").toString()),
            listOf("./gradlew", "--console=plain", "-q", "check"),
            listOf(home.resolve(".entangler/bin/entangle").toString(), "sync", directory.resolve("repo").toString()),
        ).inOrder()
        assertThat(machine.ran.last().take(2)).containsExactly(home.resolve(".entangler/bin/entangle").toString(), "check").inOrder()
        assertThat(machine.ran.last().drop(2).map { Path.of(it).fileName.toString() }).containsExactly("OldTest.kt", "NewTest.kt", "New.kt")
        assertThat(machine.timed).containsExactly(
            listOf("./gradlew", "--console=plain", "-q", "--continue", "check"),
            listOf("./gradlew", "--console=plain", "-q", ":core:test", "--tests", "com.example.todo.core.RenameAcceptanceTest"),
        ).inOrder()
        val session = machine.sessions.single()
        assertThat(session.words.take(3)).containsExactly("claude", "-p", "/goal $PROMPT").inOrder()
        assertThat(session.words.takeLast(2)).containsExactly("--max-budget-usd", "15").inOrder()
        assertThat(session.directory).isEqualTo(directory.resolve("repo"))
        assertThat(session.environment["CLAUDE_CONFIG_DIR"]).isEqualTo(directory.resolve("home").toString())
        assertThat(session.environment["HOME"]).isEqualTo(home.toString())
        assertThat(session.limit).isEqualTo(Duration.ofSeconds(90))
        assertThat(json(directory.resolve("home/settings.json").readText()).child("hooks").keys).containsExactly("PreToolUse", "Stop")
        assertThat(records(directory.resolve("transcript.jsonl"))).hasSize(8)
        assertThat(directory.resolve("repo/app/build").exists()).isFalse()
        assertThat(directory.resolve("repo/core/src/test/kotlin/com/example/todo/core/RenameAcceptanceTest.kt").exists()).isFalse()
    }

    @Test
    fun `repeats each task on every model in both arms with the requested cap and executable`() {
        val home = temporary()
        val machine = machine(home)
        machine.tick = 1

        val words =
            listOf("run", "--harness", "claude", "--model", "a", "b", "--repeats", "2", "--command", "direct") +
                listOf("--session-cap", "2.5", "--no-goal")
        val result = evals(machine, places(home)).test(words)

        assertThat(result.stderr).isEmpty()
        assertThat(machine.sessions.map { it.words[4] }).containsExactly("a", "a", "b", "b", "a", "a", "b", "b").inOrder()
        assertThat(machine.sessions.map { it.words.take(3) + it.words.last() }.toSet())
            .containsExactly(listOf("direct", "-p", PROMPT, "2.5"))
        assertThat(records(places(home).results).map { it.need("arm") }.take(2)).containsExactly("on", "off").inOrder()
        assertThat(records(places(home).results).last()["entangler"].toString()).isEqualTo("null")
    }

    @Test
    fun `filters tasks by id and level`() {
        val home = temporary()
        val machine = machine(home)
        val places = places(home)

        val other = evals(machine, places).test(listOf("run", "--harness", "claude", "--model", "a", "--tasks", "undo,sync"))
        val heavy = evals(machine, places).test(listOf("run", "--harness", "claude", "--model", "a", "--levels", "heavy"))
        val both = listOf("run", "--harness", "claude", "--model", "a", "--levels", "easy,heavy", "--tasks", "rename", "--arms", "off")
        val easy = evals(machine, places).test(both)

        assertThat(other.statusCode + heavy.statusCode + easy.statusCode).isEqualTo(0)
        assertThat(machine.sessions).hasSize(1)
    }

    @Test
    fun `starts no more sessions once the budget is spent`() {
        val home = temporary()
        val machine = machine(home)
        home.file("checkout/evals/var/results.jsonl", "{\"cost_usd\": 1.5}\n{\"cost_usd\": 0.755}\n")

        val result = evals(machine, places(home)).test(listOf("run", "--harness", "claude", "--model", "a", "--cap", "2.25"))

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("stopped: $2.25 is already spent, and the cap is $2.25\n")
        assertThat(machine.sessions).isEmpty()
    }

    @Test
    fun `stops if the harness leaves its assigned home untouched`() {
        val home = temporary()
        val machine = machine(home)
        machine.touches = false

        val result = evals(machine, places(home)).test(listOf("run", "--harness", "claude", "--model", "a"))

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).startsWith(UNTOUCHED + "name its own executable with --command")
        assertThat(records(places(home).results)).isEmpty()
    }

    @Test
    fun `requires a model and either the Claude Code or Codex harness`() {
        val home = temporary()
        val program = evals(machine(home), places(home))

        assertThat(program.test(listOf("run", "--model", "a")).stderr).contains("missing option --harness")
        assertThat(program.test(listOf("run", "--harness", "claude")).stderr).contains("missing option --model")
        assertThat(program.test(listOf("run", "--harness", "other", "--model", "a")).stderr).contains("invalid choice: other")
    }

    @Test
    fun `gives Codex its own home and calculates cost from token usage`() {
        val home = temporary()
        val machine = machine(home)
        machine.ended = Ended(events(CODEX_EVENTS), 5.0, 3, "boom")
        home.file("codex/config.toml", "model_provider = \"corp\"\n")
        home.file("codex/auth.json", "{}")

        val words = listOf("run", "--harness", "codex", "--model", "openai.gpt-6.1-sol", "--home", "$home/codex", "--arms", "off")
        val result = evals(machine, places(home)).test(words)

        val row = records(places(home).results).single()
        assertThat(result.stdout).contains("\$0.00  check FAIL")
        assertThat(row.number("cost_usd")).isEqualTo(0.00359)
        assertThat(row.need("errors")).isEqualTo("boom")
        assertThat(machine.sessions.single().environment.keys).contains("CODEX_HOME")
        assertThat(machine.sessions.single().words.take(2)).containsExactly("codex", "exec").inOrder()
    }

    @Test
    fun `reuses an existing template and requires an Android SDK to create one`() {
        val home = temporary()
        val places = places(home)
        val machine = machine(home)

        template(machine, places)
        assertThat(machine.ran).isEmpty()

        places.template.resolve(".git").toFile().delete()
        assertThat(assertThrows<PrintMessage> { template(machine, places) }).hasMessageThat().contains("set ANDROID_HOME to an Android SDK")
    }

    @Test
    fun `copies the to-do app without build outputs, then commits and builds the template`() {
        val home = temporary()
        val places = places(home)
        val machine = machine(home)
        places.template.resolve(".git").toFile().delete()
        home.resolve("Library/Android/sdk").createDirectories()
        home.file("checkout/regression/todo/app/Main.kt", "main")
        home.file("checkout/regression/todo/app/build/out", "x")
        home.file("checkout/regression/todo/local.properties", "sdk.dir=/elsewhere")

        template(machine, places)

        assertThat(places.template.resolve("app/Main.kt").readText()).isEqualTo("main")
        assertThat(places.template.resolve("app/build").exists()).isFalse()
        assertThat(places.template.resolve("local.properties").readText()).isEqualTo("sdk.dir=$home/Library/Android/sdk\n")
        assertThat(machine.ran.map { it.drop(7).first() }).containsExactly("init", "add", "commit", "update-ref", "symbolic-ref").inOrder()
        assertThat(machine.timed).containsExactly(listOf("./gradlew", "--console=plain", "-q", "check"))
    }

    @Test
    fun `rejects a template that fails its own check`() {
        val home = temporary()
        val places = places(home)
        val machine = machine(home)
        places.template.resolve(".git").toFile().delete()
        home.resolve("Library/Android/sdk").createDirectories()
        home.resolve("checkout/regression/todo").createDirectories()
        machine.outcome = { Outcome(1, "it broke", 1.0) }

        val refused = assertThrows<PrintMessage> { template(machine, places) }

        assertThat(refused).hasMessageThat().isEqualTo("the to-do app does not pass its own check:\nit broke")
    }

    @Test
    fun `lists failed tasks once each in sorted order`() {
        val output = "Execution failed for task ':b:lint'.\nx\nExecution failed for task ':a:test'.\nExecution failed for task ':b:lint'.\n"

        assertThat(failed(output)).containsExactly(":a:test", ":b:lint").inOrder()
        assertThat(failed("BUILD SUCCESSFUL")).isEmpty()
    }
}
