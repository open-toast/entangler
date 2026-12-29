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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.Headless
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.sessionOf
import com.toasttab.entangler.harness.opencode.OpenCode
import com.toasttab.entangler.harness.pi.Pi
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.TasksAsked
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class AgentSession(
    private val clock: InstantSource
) : CliktCommand(name = "agent-session") {
    private val harness by option(help = "The harness to run").choice(*HARNESSES).default("claude")
    private val command by option(help = "The harness's executable, by default the harness's name")
    private val model by option(help = "The model the session runs on, by default haiku for Claude Code and the harness's own choice otherwise")
    private val transcript by option(help = "A file to save what the harness printed in").path()
    private val scripted by option(help = "llmposter's executable, which then answers Claude Code, pi or OpenCode in a model's place").path()

    override fun help(context: Context): String =
        """
        A real agent that changes a file through the shell and has to leave it passing static analysis.

        Starts a headless Claude Code, Codex, Devin, Antigravity, pi or OpenCode session in the to-do app's worktree with
        the installed hooks, and asks it to write the scratch file with a shell command and to leave it passing the
        repository's static analysis. Holds when the worker heard of the agent's shell commands, every analyzer checked the
        file the agent leaves and found no problems in it, and the agent never asked Gradle for the tasks the analyzers
        repeat, which is what the worker's advice is for.

        The agent decides what it does, so this can fail without a regression: read what it did, which --transcript saves as
        the harness printed it, before concluding. Runs only where the harness is installed and signed in, costs a few
        cents, and builds the to-do app first, which needs an Android SDK. For Codex the hooks must already be trusted in
        the Codex home the command runs with. Devin runs with every tool call approved and Antigravity in its auto mode,
        since nobody is there to approve a shell command. pi asks nobody before it runs one, and OpenCode runs with a server
        of its own that approves what its settings do not deny. A machine with more than one install of a harness names the
        one to run with --command, as in --harness codex --command codex-alt.

        With --scripted no model is called and nothing is left to the agent: llmposter answers Claude Code, pi or OpenCode
        from a script that writes the file with problems, stops, and writes the file again only when the stop was held for
        the file's findings. The session runs in a Claude Code home of its own with entangler's hooks alone, taken from the
        home they are installed for and sent to this installation's worker. A pi or OpenCode session runs in a home
        directory of its own that holds the extension or plugin this build installs, which reaches this installation's
        launcher. It also has to have been told a finding. No sign-in is needed.
        """.trimIndent()

    override fun run() {
        val status =
            withTodo(telling = true, scratch = listOf(Scratch.RELATIVE)) { prepared ->
                val worker = prepared.worker
                val started = clock.millis()
                val ran = scripted?.let { scripted(it, prepared) } ?: run(agent(harness, command, model), prepared.worktree, LIMIT)
                transcript?.writeText(ran.output)
                judge(prepared.checks, harness, ran, prepared.worktree.resolve(Scratch.RELATIVE), scripted != null, {
                    worker.latest(harness, started)
                }, worker::eventsOf) {
                    worker.launcher("check", it.toString())
                }
            }
        throw ProgramResult(status)
    }

    private fun scripted(executable: Path, prepared: Prepared): Ran {
        val installation = prepared.installation
        val session =
            when (harness) {
                "claude" -> {
                    val settings = installedHooks(installation)
                    Scripting(SCRIPTED, CLAUDE_SHELL, described = true, model = null) { home, origin ->
                        scriptedHome(home, settings)
                        scriptedEnvironment(System.getenv(), home, origin)
                    }
                }

                "pi" ->
                    Scripting(SCRIPTED_PI, PI_SHELL, described = false, model = PI_MODEL) { home, origin ->
                        scriptedPiSession(home, Pi().setup, installation.launcher, origin, System.getenv())
                    }

                "opencode" ->
                    Scripting(SCRIPTED_OPENCODE, OPENCODE_SHELL, described = false, model = OPENCODE_MODEL) { home, origin ->
                        scriptedOpenCodeSession(home, OpenCode().setup, installation.launcher, origin, System.getenv())
                    }

                else -> throw refusal("--scripted answers Claude Code, pi and OpenCode only")
            }
        val directory = installation.home.resolve(session.directory)
        return ScriptedModel(executable, directory, script(session.shell, session.described), clock).use { model ->
            val environment = session.environment(directory.resolve("home"), model.origin)
            run(agent(harness, command, this.model ?: session.model), prepared.worktree, LIMIT, environment = environment)
        }
    }

    @Suppress("NoRawJson")
    private fun installedHooks(installation: Installation): JsonObject {
        val installed = installedSettings(System.getenv(), System.getProperty("user.home"))
        return installed
            .takeIf { it.exists() }
            ?.let { Json.parseToJsonElement(it.readText()) as? JsonObject }
            ?.let { scriptedSettings(it, installation.launcher, installation.port) }
            ?: throw refusal("$installed has no entangler hooks: run bin/entangle install claude first")
    }
}

private class Scripting(
    val directory: String,
    val shell: String,
    val described: Boolean,
    val model: String?,
    val environment: (Path, String) -> Map<String, String>,
)

internal fun agent(harness: String, command: String?, model: String?): List<String> =
    Headless(harness, command, model, tools = "Bash", budget = "1.00").words(PROMPT)

internal fun judge(
    checks: Checks,
    harness: String,
    ran: Ran,
    path: Path,
    scripted: Boolean,
    latest: () -> String?,
    eventsOf: (String) -> List<LoggedEvent>,
    check: (Path) -> String,
) {
    val session = sessionOf(objects(ran.output.lineSequence())) ?: latest()
    checks.expect(ran.status == 0 && session != null, "the $harness session ran", ran.errors.takeLast(ERRORS_KEPT))
    val events = session?.let { eventsOf(it) }.orEmpty()
    val asked = events.mapNotNull { it.tasks }.filter { it != TasksAsked() }.map { "\"${it.asked}\": ${it.verdict}" }
    val heard = events.filter { !it.tool.isNullOrEmpty() }.map { it.event }.toSortedSet()
    checks.expect("PostToolUse" in heard, "the worker heard of its shell commands", "tool events recorded for session $session: $heard")
    val told = events.sumOf { it.told.size }
    checks.print("      findings told: $told; stops blocked: ${events.count { it.blocked }}")
    if (scripted) {
        checks.expect(told > 0, "the session was told what the analyzers found in the file it first wrote", "no finding was told")
    }
    checks.expect(asked.isEmpty(), "the agent did not ask Gradle for the tasks the analyzers repeat", asked)
    val report = if (path.exists()) check(path) else "the agent left no file"
    val analyses = checked(report).values.firstOrNull().orEmpty()
    val passed = Scratch.ANALYZERS.all { " OK " in analyses[it]?.line.orEmpty() } && analyses.values.all { it.findings.isEmpty() }
    checks.expect(passed, "every analyzer checked the file the agent left and found no problems", report)
}

private const val PROMPT =
    "Use only shell commands, and no subagents. Step 1: with one shell command (a heredoc), create the file ${Scratch.RELATIVE} " +
        "containing package ${Scratch.PACKAGE} and a public class ${Scratch.NAME} with one function: " +
        "fun now(): Long = java.time.Instant.now().toEpochMilli(). Step 2: leave the file passing this " +
        "repository's static analysis (Spotless, detekt and Android lint). Change the class in whatever way that takes, with shell " +
        "commands. Do not commit and do not switch to another worktree: this one is yours for this task."
private val LIMIT = Duration.ofMinutes(20)
private const val SCRIPTED = "var/regression-scripted"
private const val SCRIPTED_PI = "var/regression-scripted-pi"
private const val SCRIPTED_OPENCODE = "var/regression-scripted-opencode"
private val HARNESSES = arrayOf("claude", "codex", "devin", "agy", "pi", "opencode")
private const val ERRORS_KEPT = 600
