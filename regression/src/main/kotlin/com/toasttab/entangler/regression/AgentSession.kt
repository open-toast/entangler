package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.sessionOf
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal class AgentSession : CliktCommand(name = "agent-session") {
    private val harness by option(help = "The harness to run").choice("claude", "codex").default("claude")
    private val command by option(help = "The harness's executable, by default the harness's name")
    private val model by option(help = "The model the session runs on, by default haiku for Claude Code and Codex's own choice")
    private val transcript by option(help = "A file to save what the harness printed in").path()

    override fun help(context: Context): String =
        """
        A real agent that changes a file through the shell and has to leave it passing static analysis.

        Starts a headless Claude Code or Codex session in the to-do app's worktree with the installed hooks, and asks it to write
        the scratch file with a shell command and to leave it passing the repository's static analysis. Holds when the worker
        heard of the agent's shell commands, every analyzer checked the file the agent leaves and found no problems in it, and the
        agent never asked Gradle for the tasks the analyzers repeat, which is what the worker's advice is for.

        The agent decides what it does, so this can fail without a regression: read what it did, which --transcript saves as the
        harness printed it, before concluding. Runs only where the harness is installed and signed in, costs a few cents, and
        builds the to-do app first, which needs an Android SDK. For Codex the hooks must already be trusted in the Codex home the
        command runs with. A machine with more than one install of a harness names the one to run with --command, as in
        --harness codex --command codex-alt.
        """.trimIndent()

    override fun run() {
        val installation = Installation.current()
        val worker = Worker(installation)
        val todo = Todo(installation)
        val worktree = todo.prepare()
        val path = worktree.resolve(Scratch.RELATIVE)
        worker.requireTelling()
        todo.refuseChanged(worktree)
        val checks = Checks(::println)
        try {
            val ran = run(agent(harness, command, model), worktree, LIMIT)
            transcript?.writeText(ran.output)
            AgentJudgment(checks, ::println, worker::eventsOf) { worker.launcher("check", it.toString()) }.judge(harness, ran, path)
        } finally {
            path.deleteIfExists()
        }
        throw ProgramResult(checks.finish())
    }
}

internal fun agent(harness: String, command: String?, model: String?): List<String> =
    if (harness == "claude") {
        listOf(command ?: "claude", "-p", PROMPT, "--strict-mcp-config", "--model", model ?: "haiku", "--allowedTools", "Bash") +
            listOf("--output-format", "stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd", "1.00")
    } else {
        listOf(command ?: "codex", "exec", "--json", "--ephemeral", "-s", "workspace-write") +
            model?.let { listOf("-m", it) }.orEmpty() +
            PROMPT
    }

internal class AgentJudgment(
    private val checks: Checks,
    private val print: (String) -> Unit,
    private val eventsOf: (String) -> List<JsonObject>,
    private val check: (Path) -> String,
) {
    fun judge(harness: String, ran: Ran, path: Path) {
        val session = sessionOf(ran.output)
        checks.expect(ran.status == 0 && session != null, "the $harness session ran", ran.errors.takeLast(ERRORS_KEPT))
        val events = session?.let { eventsOf(it) }.orEmpty()
        val asked = events.filter { it.has("tasks") }.map { it.child("tasks") }.map { "${it["asked"]}: ${it.text("verdict")}" }
        val heard = events.filter { it.has("tool") }.mapNotNull { it.text("event") }.toSortedSet()
        checks.expect("PostToolUse" in heard, "the worker heard of its shell commands", "tool events recorded for session $session: $heard")
        val told = events.sumOf { it.items("told").size }
        print("      findings told: $told; stops blocked: ${events.count { it.has("blocked") }}")
        checks.expect(asked.isEmpty(), "the agent did not ask Gradle for the tasks the analyzers repeat", asked)
        val report = if (path.exists()) check(path) else "the agent left no file"
        val analyses = checked(report).values.firstOrNull().orEmpty()
        val passed = Scratch.ANALYZERS.all { " OK " in analyses[it]?.line.orEmpty() } && analyses.values.all { it.findings.isEmpty() }
        checks.expect(passed, "every analyzer checked the file the agent left and found no problems", report)
    }
}

internal fun sessionOf(output: String): String? =
    sessionOf(objects(output.lineSequence()))

private const val PROMPT =
    "Use only shell commands, and no subagents. Step 1: with one shell command (a heredoc), create the file ${Scratch.RELATIVE} " +
        "containing package ${Scratch.PACKAGE} and a public class ${Scratch.NAME} with one function: " +
        "fun now(): Long = java.time.Instant.now().toEpochMilli(). Step 2: leave the file passing this " +
        "repository's static analysis (Spotless, detekt and Android lint). Change the class in whatever way that takes, with shell " +
        "commands. Do not commit and do not switch to another worktree: this one is yours for this task."
private val LIMIT = Duration.ofMinutes(20)
private const val ERRORS_KEPT = 600
