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
import com.toasttab.entangler.client.text
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.TasksAsked
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class ShellSession(
    private val site: () -> Site,
    private val clock: Clock,
    private val pause: (Duration) -> Unit
) : CliktCommand(name = "shell-session") {
    override fun help(context: Context): String =
        """
        A session that changes files only through the shell, in a checkout other than the one it was started in.

        Sends the worker the hook events an agent runtime would, as a session started in the main checkout of the to-do app's
        repository whose shell commands change into its second worktree, and writes the scratch file there as those commands
        would. Holds when:

        - a session that starts in the repository is told which Gradle tasks the analyzers repeat;

        - nothing is told about a file with conflict markers in it;

        - the problems a shell command wrote are told at a later shell command, an unformatted file with the command that formats it;

        - a command that asks Gradle for those tasks is told what their analyzers find in what the branch changes, once;

        - once the branch introduces nothing, the agent is told the tasks were not needed;

        - a layout a shell command wrote is told with what lint says of it, a command that asks Gradle for lint is told the same,
          and once the layout is deleted that the task was not needed;

        - the commands the advice names do what it says: check prints what the analyzers find and ends with a line that says
          whether anything is wrong, and format rewrites as Spotless would;

        - no reply refuses or changes a command, and a stop is not blocked once the file is clean.

        Builds the to-do app first, which needs an Android SDK. No model is called.
        """.trimIndent()

    override fun run() {
        val status =
            withTodo(site(), telling = true, scratch = listOf(Scratch.RELATIVE, Scratch.LAYOUT_RELATIVE)) { prepared ->
                val worker = prepared.worker
                val id = "regression-${clock.millis()}"
                val replay =
                    Replay(
                        checks = prepared.checks,
                        session = HookSession(worker::ask, id, prepared.todo.main.toRealPath()),
                        launcher = prepared.site.installation.launcher.toString(),
                        worktree = prepared.worktree,
                        launch = { worker.launcher(*it.toTypedArray()) },
                        events = { worker.eventsOf(id) },
                        clock = clock,
                        pause = pause,
                    )
                replay.start()
                replay.conflict()
                replay.problems()
                replay.gradleTasks()
                replay.clean()
                replay.layout()
                replay.unformatted()
                replay.stop()
            }
        throw ProgramResult(status)
    }
}

internal class Replay(
    private val checks: Checks,
    private val session: HookSession,
    private val launcher: String,
    private val worktree: Path,
    private val launch: (List<String>) -> String,
    private val events: () -> List<LoggedEvent>,
    private val clock: Clock,
    private val pause: (Duration) -> Unit,
) {
    private val path = worktree.resolve(Scratch.RELATIVE)
    private val neighbor = path.parent.listDirectoryEntries().filter { it.name.endsWith(".kt") }.minBy { it.name }
    private val look = "cd $worktree && git status --short"
    private val gradle =
        "cd $worktree && ./gradlew ${Scratch.CHECK_TASKS.joinToString(" ") { "${Scratch.MODULE}:$it" }} " +
            "${Scratch.MODULE}:testDebugUnitTest 2>&1 | tail -5"
    private val apply = "cd $worktree && ./gradlew ${Scratch.MODULE}:${Scratch.FORMAT_TASK}"
    private val layout = worktree.resolve(Scratch.LAYOUT_RELATIVE)
    private val lint = "cd $worktree && ./gradlew ${Scratch.MODULE}:${Scratch.LINT_TASK} 2>&1 | tail -5"

    fun start() {
        val standing = session.hook("SessionStart")
        val tasks = Scratch.CHECK_TASKS + Scratch.FORMAT_TASK
        val what = "a session that starts in the repository is told which Gradle tasks the analyzers repeat"
        checks.expect(standing.effect == Effect.TOLD && tasks.all { it in standing.text }, what, standing.text)
        val commands = "and which commands check and format a file, both of which are tried below"
        checks.expect(named(standing.text, launcher) == listOf("check", "format"), commands, standing.text)
        session.hook("UserPromptSubmit")
    }

    fun conflict() {
        shell(Scratch.CONFLICTED)
        var told = ""
        repeat(CONFLICT_LOOKS) {
            told += look()
        }
        val analyses = events().flatMap { it.analyses }
        val analyzed = analyses.filter { it.analyzer == "spotless" }
        val failed = analyzed.any { it.outcome == "FAILED" }
        checks.expect(
            told.isEmpty() && failed,
            "nothing is told about a file with conflict markers in it",
            "$told ${analyzed.map {
                "${it.analyzer} ${it.outcome}"
            }}"
        )
    }

    fun problems() {
        shell(Scratch.PROBLEMS)
        val told = lookUntil(Duration.ofSeconds(PROBLEMS_SECONDS)) { Scratch.DETEKT_RULE in it && Scratch.LINT_RULE in it }
        checks.expect(Scratch.RELATIVE in told, "a later shell command is told about the file a shell command wrote", told)
        checks.expect(Scratch.DETEKT_RULE in told && Scratch.LINT_RULE in told, "with what detekt and lint say of it", told)
        val analyses = analyses()
        val both = analyses["detekt"]?.reports(Scratch.DETEKT_RULE) == true && analyses["lint"]?.reports(Scratch.LINT_RULE) == true
        checks.expect(both, "the check command prints the same of it", lines(analyses))
        val output = launch(listOf("check", path.toString(), neighbor.toString()))
        val names = listOf(Scratch.RELATIVE, worktree.relativize(neighbor).toString())
        val ended = ending(output).startsWith("entangler: check found problems: 2 files, ")
        checks.expect(
            output.lines().containsAll(names) && ended,
            "and takes more than one file, which its last line says it found problems in",
            output
        )
    }

    fun gradleTasks() {
        val answer = session.hook("PreToolUse", gradle)
        val tasks = Scratch.CHECK_TASKS
        val what = "a command that asks Gradle for ${tasks.joinToString(", ")} is told what their analyzers find"
        checks.expect(answer.effect == Effect.TOLD && tasks.all { it in answer.text }, what, answer)
        val found = Scratch.DETEKT_RULE in answer.text && Scratch.LINT_RULE !in answer.text
        checks.expect(found, "which is detekt's findings and not those of lint, which was not asked for", answer.text)
        val again = session.hook("PreToolUse", gradle)
        checks.expect(again.effect == Effect.NOTHING, "the same command again is told nothing, the findings having been told")
    }

    fun clean() {
        shell(Scratch.CLEAN)
        val answer = session.hook("PreToolUse", gradle)
        val unneeded = "found no problems" in answer.text && "the 1 source file this branch changes" in answer.text
        checks.expect(answer.effect == Effect.TOLD && unneeded, "once the file is clean the agent is told the tasks were not needed", answer)
        checks.expect(named(answer.text, launcher) == listOf("check"), "and how to check a file", answer.text)
        val output = launch(listOf("check", path.toString()))
        val analyses = checked(output).values.firstOrNull().orEmpty()
        val passed = analyses.isNotEmpty() && analyses.values.all { " OK " in it.line && it.findings.isEmpty() }
        val ended = ending(output) == "entangler: check passed: 1 file, 0 findings, 0 files not analyzed"
        checks.expect(passed && ended, "the check command prints no problem in it and says in its last line that it passed", lines(analyses))
    }

    fun layout() {
        layout.parent.createDirectories()
        shell(layout, Scratch.LAYOUT_RELATIVE, Scratch.LAYOUT_PROBLEMS)
        val rules = Scratch.LAYOUT_RULES
        val told = lookUntil(Duration.ofSeconds(PROBLEMS_SECONDS)) { text -> rules.all { it in text } }
        val later = "a later shell command is told what lint says of a layout a shell command wrote"
        checks.expect(Scratch.LAYOUT_RELATIVE in told && rules.all { it in told }, later, told)
        val answer = session.hook("PreToolUse", lint)
        val found = answer.effect == Effect.TOLD && Scratch.LINT_TASK in answer.text && rules.all { it in answer.text }
        checks.expect(found, "a command that asks Gradle for ${Scratch.LINT_TASK} is told what lint finds in the layout", answer)
        val remove = "cd $worktree && rm ${Scratch.LAYOUT_RELATIVE}"
        session.hook("PreToolUse", remove)
        layout.deleteIfExists()
        session.hook("PostToolUse", remove)
        val after = session.hook("PreToolUse", lint)
        val unneeded = "found no problems" in after.text && "the 1 source file this branch changes" in after.text
        checks.expect(
            after.effect == Effect.TOLD && unneeded,
            "once the layout is deleted the agent is told ${Scratch.LINT_TASK} was not needed",
            after
        )
    }

    fun unformatted() {
        shell(Scratch.UNFORMATTED)
        val told = lookUntil(Duration.ofSeconds(UNFORMATTED_SECONDS)) { SPOTLESS_FORMAT in it }
        val command = "$launcher format $path"
        val later = "a later shell command is told that Spotless would rewrite an unformatted file, with the command that formats it"
        checks.expect("To format: $command" in told, later, told)
        val answer = session.hook("PreToolUse", apply)
        val rewrite = SPOTLESS_FORMAT in answer.text && "found no problems" !in answer.text
        val what = "${Scratch.FORMAT_TASK} on an unformatted file is told that Spotless would rewrite it"
        checks.expect(answer.effect == Effect.TOLD && rewrite, what, answer)
        checks.expect(command in answer.text, "and the command that formats the file", answer.text)
        val output = launch(listOf("format", path.toString()))
        checks.expect("formatted" in output && path.readText() == Scratch.CLEAN, "which rewrites the file as Spotless would", output)
        session.hook("PostToolUse", apply)
        val after = session.hook("PreToolUse", apply)
        val unneeded = "after which the agent is told ${Scratch.FORMAT_TASK} was not needed"
        checks.expect(after.effect == Effect.TOLD && "found no problems" in after.text, unneeded, after)
    }

    fun stop() {
        val stop = session.hook("Stop")
        checks.expect(stop.effect != Effect.BLOCKED, "a stop is not blocked once the file is clean", stop.text)
        checks.expect(session.intervened.isEmpty(), "no reply refused or changed a command", session.intervened)
        val verdicts = events().mapNotNull { it.tasks }.filter { it != TasksAsked() }.map { it.verdict }.sorted()
        val what = "the event log records what the analyzers found at each of the seven requests"
        checks.expect(verdicts == VERDICTS, what, verdicts)
    }

    private fun shell(content: String) {
        shell(path, Scratch.RELATIVE, content)
    }

    private fun shell(file: Path, relative: String, content: String) {
        val command = "cd $worktree && python3 - <<'PY'\nopen('$relative', 'w').write(...)\nPY"
        session.hook("PreToolUse", command)
        file.writeText(content)
        session.hook("PostToolUse", command)
    }

    private fun look(): String {
        pause(Duration.ofSeconds(1))
        return session.hook("PreToolUse", look).text + session.hook("PostToolUse", look).text
    }

    private fun lookUntil(limit: Duration, enough: (String) -> Boolean): String {
        val deadline = clock.instant() + limit
        var told = ""
        while (clock.instant() < deadline && !enough(told)) {
            told += look()
        }
        return told
    }

    private fun analyses(): Map<String, Analysis> =
        checked(launch(listOf("check", path.toString()))).values.firstOrNull().orEmpty()

    private fun ending(output: String): String =
        output.trimEnd().substringAfterLast('\n')

    private fun lines(analyses: Map<String, Analysis>): String =
        analyses.values.joinToString("\n") { it.line }
}

private val VERDICTS = List(3) { "nothing found" } + List(4) { "problems found" }
private const val SPOTLESS_FORMAT = " spotless format: "
private const val CONFLICT_LOOKS = 4
private const val PROBLEMS_SECONDS = 60L
private const val UNFORMATTED_SECONDS = 30L
