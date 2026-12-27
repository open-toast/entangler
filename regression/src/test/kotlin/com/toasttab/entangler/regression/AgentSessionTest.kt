package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

private const val STARTED = """{"type":"system","session_id":"session-1"}"""
private const val HEARD = """{"event": "PostToolUse", "tool": "Bash"}"""
private val PASSING =
    """
    app/src/main/kotlin/com/example/todo/EntanglerRegression.kt
      lint       OK        81.3 ms
      detekt-tr  OK        40.0 ms
      detekt     OK        cached
      spotless   OK        2.0 ms
    """.trimIndent() + "\n"

private fun withoutPrompt(command: List<String>): List<String> =
    command.filterNot { Scratch.RELATIVE in it }

private class Judged(
    report: String = PASSING,
    vararg events: String
) {
    val printed = mutableListOf<String>()
    val sessions = mutableListOf<String>()
    val checked = mutableListOf<Path>()
    val path: Path = Files.createTempDirectory("agent").resolve("Scratch.kt").also { it.writeText(Scratch.CLEAN) }
    val judgment =
        AgentJudgment(
            Checks(printed::add),
            printed::add,
            { session -> events.map { Json.parseToJsonElement(it).jsonObject }.also { sessions += session } },
            { file -> report.also { checked += listOf(file) } },
        )

    fun failed(): List<String> =
        printed.filter { it.startsWith("FAIL") }
}

class AgentSessionTest {
    @Test
    fun `runs Claude Code headless on haiku with only the shell and streams events`() {
        val command = agent("claude", null, null)

        assertThat(withoutPrompt(command))
            .containsExactly(
                "claude",
                "-p",
                "--strict-mcp-config",
                "--model",
                "haiku",
                "--allowedTools",
                "Bash",
                "--output-format",
                "stream-json",
                "--verbose",
                "--no-session-persistence",
                "--max-budget-usd",
                "1.00",
            ).inOrder()
        assertThat(command.indexOf("-p")).isEqualTo(command.indexOfFirst { Scratch.RELATIVE in it } - 1)
    }

    @Test
    fun `runs Claude Code with the specified executable and model`() {
        val command = agent("claude", "claude-alt", "sonnet")

        assertThat(command.first()).isEqualTo("claude-alt")
        assertThat(command.subList(command.indexOf("--model"), command.indexOf("--model") + 2)).containsExactly("--model", "sonnet").inOrder()
        assertThat(command.drop(1)).isEqualTo(agent("claude", null, "sonnet").drop(1))
        assertThat(command).hasSize(agent("claude", null, null).size)
    }

    @Test
    fun `runs Codex headless with its default model, worktree-only writes and the prompt last`() {
        val command = agent("codex", null, null)

        assertThat(command.dropLast(1)).containsExactly("codex", "exec", "--json", "--ephemeral", "-s", "workspace-write").inOrder()
        assertThat(command.last()).contains(Scratch.RELATIVE)
    }

    @Test
    fun `runs Codex with the specified executable and model`() {
        val command = agent("codex", "codex-alt", "gpt-5")

        assertThat(command.dropLast(1))
            .containsExactly("codex-alt", "exec", "--json", "--ephemeral", "-s", "workspace-write", "-m", "gpt-5")
            .inOrder()
        assertThat(agent("codex", "codex-alt", null)).isEqualTo(listOf("codex-alt") + agent("codex", null, null).drop(1))
    }

    @Test
    fun `both harnesses get the same prompt naming the file, package and class`() {
        val prompt = agent("codex", null, null).last()

        assertThat(agent("claude", null, null)).contains(prompt)
        assertThat(prompt).contains("create the file app/src/main/kotlin/com/example/todo/EntanglerRegression.kt")
        assertThat(prompt).contains("package com.example.todo and a public class EntanglerRegression")
        assertThat(prompt).contains("Do not commit")
    }

    @Test
    fun `help describes the command and its four options without running it`() {
        val result = AgentSession().test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(result.stdout).contains("Usage: agent-session")
        assertThat(result.stdout).contains("A real agent")
        assertThat(result.stdout).contains("--harness=(claude|codex)")
        listOf("--command", "--model", "--transcript").forEach { assertThat(result.stdout).contains(it) }
    }

    @Test
    fun `rejects harnesses other than Claude Code and Codex`() {
        val result = AgentSession().test("--harness gemini")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stdout).isEmpty()
        assertThat(result.stderr).contains("invalid value for --harness: invalid choice: gemini. (choose from claude, codex)")
    }

    @Test
    fun `rejects unknown options`() {
        val result = AgentSession().test("--budget 2")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("no such option --budget")
    }

    @Test
    fun `rejects an option without a value`() {
        val refused = listOf("--harness", "--command", "--model", "--transcript").map { AgentSession().test(it) }

        assertThat(refused.map { it.statusCode }).containsExactly(1, 1, 1, 1)
        assertThat(refused.map { it.stderr }.filterNot { "requires a value" in it }).isEmpty()
    }

    @Test
    fun `rejects positional arguments`() {
        val result = AgentSession().test("--harness codex now")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("got unexpected extra argument (now)")
    }

    @Test
    fun `passes if the session ran, the worker heard it and its file passes checks`() {
        val judged = Judged(PASSING, HEARD, """{"event": "Stop", "blocked": true, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}]}""")

        judged.judgment.judge("claude", Ran(0, STARTED, "warnings"), judged.path)

        assertThat(judged.printed)
            .containsExactly(
                "ok    the claude session ran",
                "ok    the worker heard of its shell commands",
                "      findings told: 2; stops blocked: 1",
                "ok    the agent did not ask Gradle for the tasks the analyzers repeat",
                "ok    every analyzer checked the file the agent left and found no problems",
            ).inOrder()
        assertThat(judged.sessions).containsExactly("session-1")
        assertThat(judged.checked).containsExactly(judged.path)
    }

    @Test
    fun `a failed harness fails the session check and shows the end of stderr`() {
        val judged = Judged(PASSING, HEARD)

        judged.judgment.judge("codex", Ran(2, STARTED, "x".repeat(700) + "\nnot signed in"), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the codex session ran")
        assertThat(judged.printed.subList(1, 3)).containsExactly("        " + "x".repeat(200), "        not signed in").inOrder()
    }

    @Test
    fun `missing session id fails both the run and shell event checks`() {
        val judged = Judged(PASSING, HEARD)

        judged.judgment.judge("claude", Ran(0, "Reading prompt\n", ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the claude session ran", "FAIL  the worker heard of its shell commands").inOrder()
        assertThat(judged.printed).contains("        tool events recorded for session null: []")
        assertThat(judged.printed).contains("      findings told: 0; stops blocked: 0")
        assertThat(judged.sessions).isEmpty()
    }

    @Test
    fun `shell commands with only PreToolUse events fail the session check`() {
        val judged = Judged(PASSING, HEARD.replace("Post", "Pre"), """{"event": "PostToolUse"}""", """{"event": "Stop", "tool": ""}""")

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the worker heard of its shell commands")
        assertThat(judged.printed).contains("        tool events recorded for session session-1: [PreToolUse]")
    }

    @Test
    fun `reports the command and reply when an agent asks Gradle to run tasks the analyzers cover`() {
        val judged = Judged(PASSING, HEARD, """{"event": "PreToolUse", "tasks": {"asked": ["detekt"], "verdict": "problems found"}}""")

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the agent did not ask Gradle for the tasks the analyzers repeat")
        assertThat(judged.printed).contains("        [[\"detekt\"]: problems found]")
    }

    @Test
    fun `fails without checking the file if the agent never created it`() {
        val judged = Judged(PASSING, HEARD)
        Files.delete(judged.path)

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  every analyzer checked the file the agent left and found no problems")
        assertThat(judged.printed.last()).isEqualTo("        the agent left no file")
        assertThat(judged.checked).isEmpty()
    }

    @Test
    fun `fails with check output for findings, non-OK results or missing analyzer results`() {
        val reports =
            listOf(
                PASSING.replace("cached\n", "cached\n    3:7 UndocumentedPublicClass: Missing.\n"),
                PASSING.replace("detekt-tr  OK     ", "detekt-tr  SKIPPED"),
                PASSING.lines().filterNot { "spotless" in it }.joinToString("\n"),
                "",
            )

        val judged = reports.map { report -> Judged(report, HEARD).also { it.judgment.judge("claude", Ran(0, STARTED, ""), it.path) } }

        judged.forEach { assertThat(it.failed()).containsExactly("FAIL  every analyzer checked the file the agent left and found no problems") }
        assertThat(judged[0].printed).contains("            3:7 UndocumentedPublicClass: Missing.")
        assertThat(judged[1].printed).contains("          detekt-tr  SKIPPED   40.0 ms")
    }

    @Test
    fun `uses the first session id from Claude Code events`() {
        val output = """{"type":"system","session_id":"first"}""" + "\n" + """{"type":"result","session_id":"second"}""" + "\n"

        assertThat(sessionOf(output)).isEqualTo("first")
    }

    @Test
    fun `uses the thread id from Codex events`() {
        assertThat(sessionOf("""{"type":"thread.started","thread_id":"thread"}""")).isEqualTo("thread")
    }

    @Test
    fun `skips non-event lines and empty ids`() {
        val output = listOf("Reading prompt", "[1, 2]", """{"session_id":""}""", """{"session_id":"","thread_id":"thread"}""").joinToString("\n")

        assertThat(sessionOf(output)).isEqualTo("thread")
    }

    @Test
    fun `returns no session if output has no id`() {
        assertThat(sessionOf("")).isNull()
        assertThat(sessionOf("""{"type":"error"}""")).isNull()
    }
}
