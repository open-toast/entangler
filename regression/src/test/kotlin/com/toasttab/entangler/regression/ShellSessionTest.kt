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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.log.LoggedAnalysis
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.TasksAsked
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val LAUNCHER = "/opt/entangler/bin/entangle"
private const val NEIGHBOR = "${Scratch.SOURCE_DIRECTORY}/TaskFormatter.kt"
private const val COMMANDS = "To check: $LAUNCHER check <file>\nTo format: $LAUNCHER format <file>"
private const val STANDING = "Skip spotlessCheck, detekt and spotlessApply.\n$COMMANDS"
private const val UNNEEDED = "The analyzers found no problems in the 1 source file this branch changes.\nTo check: $LAUNCHER check <file>"
private const val REWRITE = "  7:0 spotless format: Spotless would rewrite this file"
private const val LINTED =
    "${Scratch.LAYOUT_RELATIVE}\n  7:6 lint ContentDescription: Missing.\n  13:9 lint DuplicateIds: Twice.\n  17:9 lint HardcodedText: Hardcoded."
private const val LAYOUT_NEVER_TOLD = "FAIL  a later shell command is told what lint says of a layout a shell command wrote"
private const val LINT_UNTOLD = "FAIL  a command that asks Gradle for lintDebug is told what lint finds in the layout"
private const val LINT_STILL_NEEDED = "FAIL  once the layout is deleted the agent is told lintDebug was not needed"
private const val DENIAL = """{"hookSpecificOutput": {"permissionDecision": "deny"}}"""
private val FAILED_ANALYSIS = LoggedEvent(analyses = listOf(LoggedAnalysis(analyzer = "spotless", outcome = "FAILED")))
private const val NEVER_TOLD =
    "FAIL  a later shell command is told that Spotless would rewrite an unformatted file, with the command that formats it"
private val HELD =
    listOf(
        "ok    a session that starts in the repository is told which Gradle tasks the analyzers repeat",
        "ok    and which commands check and format a file, both of which are tried below",
        "ok    nothing is told about a file with conflict markers in it",
        "ok    a later shell command is told about the file a shell command wrote",
        "ok    with what detekt and lint say of it",
        "ok    the check command prints the same of it",
        "ok    and takes more than one file, which its last line says it found problems in",
        "ok    a command that asks Gradle for spotlessCheck, detekt is told what their analyzers find",
        "ok    which is detekt's findings and not those of lint, which was not asked for",
        "ok    the same command again is told nothing, the findings having been told",
        "ok    once the file is clean the agent is told the tasks were not needed",
        "ok    and how to check a file",
        "ok    the check command prints no problem in it and says in its last line that it passed",
        "ok    a later shell command is told what lint says of a layout a shell command wrote",
        "ok    a command that asks Gradle for lintDebug is told what lint finds in the layout",
        "ok    once the layout is deleted the agent is told lintDebug was not needed",
        "ok    a later shell command is told that Spotless would rewrite an unformatted file, with the command that formats it",
        "ok    spotlessApply on an unformatted file is told that Spotless would rewrite it",
        "ok    and the command that formats the file",
        "ok    which rewrites the file as Spotless would",
        "ok    after which the agent is told spotlessApply was not needed",
        "ok    a stop is not blocked once the file is clean",
        "ok    no reply refused or changed a command",
        "ok    the event log records what the analyzers found at each of the seven requests",
    )

private fun told(context: String): String =
    if (context.isEmpty()) "" else """{"hookSpecificOutput": {"additionalContext": ${Json.encodeToString(String.serializer(), context)}}}"""

private fun verdict(found: String): LoggedEvent =
    LoggedEvent(tasks = TasksAsked(verdict = found))

private class Ticking : Clock() {
    var now: Instant = Instant.EPOCH

    override fun instant(): Instant =
        now

    override fun getZone(): ZoneId =
        ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock =
        this
}

private class Session(
    val worktree: Path
) {
    val path: Path = worktree.resolve(Scratch.RELATIVE)
    val layout: Path = worktree.resolve(Scratch.LAYOUT_RELATIVE)
    val printed = mutableListOf<String>()
    val hooks = mutableListOf<Pair<String, String?>>()
    val launched = mutableListOf<List<String>>()
    val events = mutableListOf<LoggedEvent>()
    val pauses = mutableListOf<Duration>()
    var replying: (String, String?) -> String? = { _, _ -> null }
    var printing: (List<String>) -> String? = { null }
    private val clock = Ticking()
    private var findingsTold = false
    val replay: Replay

    init {
        worktree.resolve(NEIGHBOR).also { it.parent.createDirectories() }.writeText("")
        path.resolveSibling("Aardvark.txt").writeText("")
        replay =
            Replay(
                checks = Checks(printed::add),
                session = HookSession(::ask, "regression-1", Path.of("/repositories/todo")),
                launcher = LAUNCHER,
                worktree = worktree,
                launch = ::launch,
                events = { events },
                clock = clock,
                pause = ::pause,
            )
    }

    fun failed(): List<String> =
        printed.filter { it.startsWith("FAIL") }

    fun commands(event: String): List<String> =
        hooks.filter { it.first == event }.mapNotNull { it.second }

    private fun pause(time: Duration) {
        pauses += time
        clock.now += time
    }

    private fun content(): String =
        if (path.exists()) path.readText() else ""

    private fun ask(request: String): String {
        val event = sentEvent(request)
        val name = event.name
        val command = event.input["command"]
        hooks += name to command
        return replying(name, command) ?: told(context(name, command))
    }

    private fun context(name: String, command: String?): String =
        when {
            name == "SessionStart" -> STANDING
            command == null -> ""
            "python3" in command -> "".also { analyzed(name) }
            "git status" in command -> if (name == "PostToolUse") found() else ""
            " rm " in command -> ""
            Scratch.LINT_TASK in command -> linted()
            name == "PreToolUse" -> asked()
            else -> ""
        }

    private fun analyzed(name: String) {
        if (name == "PostToolUse" && content() == Scratch.CONFLICTED) {
            events += FAILED_ANALYSIS
        }
    }

    private fun linted(): String {
        events += verdict(if (layout.exists()) "problems found" else "nothing found")
        return if (layout.exists()) "lintDebug:\n$LINTED" else UNNEEDED
    }

    private fun found(): String =
        when (if (layout.exists()) Scratch.LAYOUT_PROBLEMS else content()) {
            Scratch.LAYOUT_PROBLEMS -> LINTED
            Scratch.PROBLEMS -> "${Scratch.RELATIVE}\n  3:7 UndocumentedPublicClass: Missing.\n  4:38 NewApi: Call requires API level 26"
            Scratch.UNFORMATTED -> "${Scratch.RELATIVE}\n$REWRITE\nTo format: $LAUNCHER format $path"
            else -> ""
        }

    private fun asked(): String {
        val content = content()
        events += verdict(if (content == Scratch.CLEAN) "nothing found" else "problems found")
        return when {
            content == Scratch.CLEAN -> UNNEEDED
            content == Scratch.UNFORMATTED -> "spotlessApply:\n${Scratch.RELATIVE}\n$REWRITE\nTo format: $LAUNCHER format $path"
            findingsTold -> ""
            else -> "spotlessCheck, detekt:\n${Scratch.RELATIVE}\n  3:7 UndocumentedPublicClass: Missing.".also { findingsTold = true }
        }
    }

    private fun launch(words: List<String>): String {
        launched += words
        return printing(words)
            ?: if (words.first() == "format") formatted() else ended(words.drop(1).joinToString("") { checked(Path.of(it)) })
    }

    private fun ended(printed: String): String {
        val files = printed.lines().count { it.isNotEmpty() && !it.startsWith(" ") }
        val findings = printed.lines().count { it.startsWith("    ") }
        val ending = if (findings > 0) "found problems" else "passed"
        return "${printed}entangler: check $ending: $files file${if (files == 1) "" else "s"}, $findings findings, 0 files not analyzed\n"
    }

    private fun formatted(): String {
        path.writeText(Scratch.CLEAN)
        return "formatted ${Scratch.RELATIVE}\n"
    }

    private fun checked(file: Path): String {
        val content = file.readText()
        val findings =
            mapOf(
                "lint" to "    4:38 NewApi: Call requires API level 26\n".takeIf { content == Scratch.PROBLEMS },
                "detekt-tr" to null,
                "detekt" to "    3:7 UndocumentedPublicClass: Missing.\n".takeIf { content == Scratch.PROBLEMS },
                "spotless" to "  $REWRITE\n".takeIf { content == Scratch.UNFORMATTED },
            )
        return findings.entries.joinToString("", "${worktree.relativize(file)}\n") { "  ${it.key} OK 1.0 ms \n" + it.value.orEmpty() }
    }
}

class ShellSessionTest {
    @TempDir
    lateinit var temporary: Path

    private var directories = 0

    private fun session(): Session =
        Session(temporary.toRealPath().resolve("shell${directories++}").createDirectories())

    @Test
    fun `all session checks pass when the worker follows its advice`() {
        val session = session()

        session.replay.start()
        session.replay.conflict()
        session.replay.problems()
        session.replay.gradleTasks()
        session.replay.clean()
        session.replay.layout()
        session.replay.unformatted()
        session.replay.stop()

        assertThat(session.printed).containsExactlyElementsIn(HELD).inOrder()
        assertThat(session.path.readText()).isEqualTo(Scratch.CLEAN)
        assertThat(session.layout.exists()).isFalse()
    }

    @Test
    fun `starts the session and submits a prompt before shell commands`() {
        val session = session()

        session.replay.start()

        assertThat(session.hooks).containsExactly("SessionStart" to null, "UserPromptSubmit" to null).inOrder()
    }

    @Test
    fun `fails with startup advice if it omits tasks or lists commands out of order`() {
        val session = session()
        session.replying = { _, _ -> told("Skip detekt and spotlessApply.\n" + COMMANDS.lines().reversed().joinToString("\n")) }

        session.replay.start()

        assertThat(session.printed.filterNot { it.startsWith("        ") })
            .containsExactly(
                "FAIL  a session that starts in the repository is told which Gradle tasks the analyzers repeat",
                "FAIL  and which commands check and format a file, both of which are tried below",
            )
            .inOrder()
        assertThat(session.printed.filter { it == "        Skip detekt and spotlessApply." }).hasSize(2)
    }

    @Test
    fun `fails if the worker gives no startup advice`() {
        val session = session()
        session.replying = { _, _ -> "" }

        session.replay.start()

        assertThat(session.failed()).hasSize(2)
    }

    @Test
    fun `sends hooks before and after the shell write and polls four times 1 s apart after a conflict`() {
        val session = session()

        session.replay.conflict()

        val write = "cd ${session.worktree} && python3 - <<'PY'\nopen('${Scratch.RELATIVE}', 'w').write(...)\nPY"
        val look = "cd ${session.worktree} && git status --short"
        assertThat(session.hooks.take(2)).containsExactly("PreToolUse" to write, "PostToolUse" to write).inOrder()
        assertThat(session.hooks.drop(2)).isEqualTo(List(4) { listOf("PreToolUse" to look, "PostToolUse" to look) }.flatten())
        assertThat(session.pauses).isEqualTo(List(4) { Duration.ofSeconds(1) })
        assertThat(session.path.readText()).isEqualTo(Scratch.CONFLICTED)
        assertThat(session.printed).containsExactly(HELD[2])
    }

    @Test
    fun `fails and shows any advice about a conflicted file`() {
        val session = session()
        session.replying = { name, command -> told("NewApi").takeIf { name == "PreToolUse" && "git status" in command.orEmpty() } }

        session.replay.conflict()

        assertThat(session.printed.first()).isEqualTo("FAIL  nothing is told about a file with conflict markers in it")
        assertThat(session.printed[1]).startsWith("        NewApiNewApiNewApiNewApi [spotless FAILED]")
    }

    @Test
    fun `fails if Spotless accepts a conflicted file even if hooks stay silent`() {
        val session = session()
        session.replying = { _, _ -> "" }

        session.replay.conflict()

        assertThat(session.failed()).containsExactly("FAIL  nothing is told about a file with conflict markers in it")
    }

    @Test
    fun `stops polling as soon as both problems are reported`() {
        val session = session()
        var looks = 0
        session.replying = { name, command -> "".takeIf { name == "PostToolUse" && "git status" in command.orEmpty() && ++looks < 3 } }

        session.replay.problems()

        assertThat(session.pauses).hasSize(3)
        assertThat(session.printed).containsExactlyElementsIn(HELD.subList(3, 7)).inOrder()
    }

    @Test
    fun `polls every second for a minute before failing on missing findings`() {
        val session = session()
        session.replying = { _, command -> "".takeIf { "git status" in command.orEmpty() } }

        session.replay.problems()

        assertThat(session.pauses).isEqualTo(List(60) { Duration.ofSeconds(1) })
        assertThat(session.printed)
            .containsExactly(
                "FAIL  a later shell command is told about the file a shell command wrote",
                "        ",
                "FAIL  with what detekt and lint say of it",
                "        ",
                HELD[5],
                HELD[6],
            )
            .inOrder()
    }

    @Test
    fun `fails if only one of detekt and lint reports findings`() {
        val session = session()
        session.replying = { _, command -> told("${Scratch.RELATIVE}\n  4:38 NewApi").takeIf { "git status" in command.orEmpty() } }

        session.replay.problems()

        assertThat(session.failed()).containsExactly("FAIL  with what detekt and lint say of it")
    }

    @Test
    fun `fails with check output if findings are missing or only one of two files is listed`() {
        val session = session()
        session.printing = { "${Scratch.RELATIVE}\n  lint OK 1.0 ms \n  detekt OK 1.0 ms \n    3:7 UndocumentedPublicClass: Missing.\n" }

        session.replay.problems()

        assertThat(session.printed.drop(2))
            .containsExactly(
                "FAIL  the check command prints the same of it",
                "          lint OK 1.0 ms ",
                "          detekt OK 1.0 ms",
                "FAIL  and takes more than one file, which its last line says it found problems in",
                "        ${Scratch.RELATIVE}",
                "          lint OK 1.0 ms ",
                "          detekt OK 1.0 ms ",
                "            3:7 UndocumentedPublicClass: Missing.",
            )
            .inOrder()
        val both = listOf("check", session.path.toString(), session.worktree.resolve(NEIGHBOR).toString())
        assertThat(session.launched).containsExactly(both.take(2), both).inOrder()
    }

    @Test
    fun `requests the module's Gradle checks and unit tests in the worktree`() {
        val session = session()
        session.path.writeText(Scratch.PROBLEMS)

        session.replay.gradleTasks()

        val command = "cd ${session.worktree} && ./gradlew :app:spotlessCheck :app:detekt :app:testDebugUnitTest 2>&1 | tail -5"
        assertThat(session.hooks).containsExactly("PreToolUse" to command, "PreToolUse" to command).inOrder()
        assertThat(session.printed).containsExactlyElementsIn(HELD.subList(7, 10)).inOrder()
    }

    @Test
    fun `fails if Gradle advice includes lint findings or repeats findings`() {
        val session = session()
        session.replying = { _, _ -> told("spotlessCheck, detekt:\n  3:7 UndocumentedPublicClass\n  4:38 NewApi") }

        session.replay.gradleTasks()

        assertThat(session.failed())
            .containsExactly(
                "FAIL  which is detekt's findings and not those of lint, which was not asked for",
                "FAIL  the same command again is told nothing, the findings having been told",
            )
            .inOrder()
    }

    @Test
    fun `fails on missing Gradle advice or missing tasks in it`() {
        val untold = session().also { it.replying = { _, _ -> "" } }
        val partial = session().also { it.replying = { _, _ -> told("detekt:\n  3:7 UndocumentedPublicClass") } }

        untold.replay.gradleTasks()
        partial.replay.gradleTasks()

        assertThat(untold.failed())
            .containsExactly(
                "FAIL  a command that asks Gradle for spotlessCheck, detekt is told what their analyzers find",
                "FAIL  which is detekt's findings and not those of lint, which was not asked for",
            )
            .inOrder()
        assertThat(untold.printed).contains("        Reply(effect=NOTHING, text=, intervened=[])")
        assertThat(partial.failed())
            .containsExactly(
                "FAIL  a command that asks Gradle for spotlessCheck, detekt is told what their analyzers find",
                "FAIL  the same command again is told nothing, the findings having been told",
            )
            .inOrder()
    }

    @Test
    fun `fails on stale findings for a clean file or advice beyond the check command`() {
        val told = session().also { it.replying = { name, _ -> told("detekt:\n  3:7 UndocumentedPublicClass").takeIf { name == "PreToolUse" } } }
        val advised = session().also { it.replying = { name, _ -> told("$UNNEEDED\n$COMMANDS").takeIf { name == "PreToolUse" } } }

        told.replay.clean()
        advised.replay.clean()

        assertThat(told.failed())
            .containsExactly("FAIL  once the file is clean the agent is told the tasks were not needed", "FAIL  and how to check a file")
            .inOrder()
        assertThat(advised.failed()).containsExactly("FAIL  and how to check a file")
        assertThat(advised.path.readText()).isEqualTo(Scratch.CLEAN)
    }

    @Test
    fun `fails if the clean report has the wrong file count`() {
        val session = session()
        session.replying = { name, _ -> told(UNNEEDED.replace("the 1 source file", "the 2 source files")).takeIf { name == "PreToolUse" } }

        session.replay.clean()

        assertThat(session.failed()).containsExactly("FAIL  once the file is clean the agent is told the tasks were not needed")
    }

    @Test
    fun `clean file check fails on findings, skipped analysis, empty output or a missing pass summary`() {
        val printing =
            listOf(
                "${Scratch.RELATIVE}\n  lint OK 1.0 ms \n  detekt OK 1.0 ms \n    3:7 UndocumentedPublicClass: Missing.\n",
                "${Scratch.RELATIVE}\n  lint OK 1.0 ms \n  detekt-tr SKIPPED 0.1 ms the module has no classes yet\n",
                "",
                "${Scratch.RELATIVE}\n  lint OK 1.0 ms \n",
            )

        val sessions = printing.map { printed -> session().also { it.printing = { printed } }.also { it.replay.clean() } }

        sessions.forEach {
            assertThat(it.failed()).containsExactly("FAIL  the check command prints no problem in it and says in its last line that it passed")
        }
        assertThat(sessions[1].printed.takeLast(2))
            .containsExactly("          lint OK 1.0 ms ", "          detekt-tr SKIPPED 0.1 ms the module has no classes yet")
            .inOrder()
    }

    @Test
    fun `writes a layout in the shell, checks it, deletes it in the shell and checks again`() {
        val session = session()

        session.replay.layout()

        val write = "cd ${session.worktree} && python3 - <<'PY'\nopen('${Scratch.LAYOUT_RELATIVE}', 'w').write(...)\nPY"
        val look = "cd ${session.worktree} && git status --short"
        val lint = "cd ${session.worktree} && ./gradlew :app:lintDebug 2>&1 | tail -5"
        val remove = "cd ${session.worktree} && rm ${Scratch.LAYOUT_RELATIVE}"
        assertThat(session.hooks)
            .containsExactly(
                "PreToolUse" to write,
                "PostToolUse" to write,
                "PreToolUse" to look,
                "PostToolUse" to look,
                "PreToolUse" to lint,
                "PreToolUse" to remove,
                "PostToolUse" to remove,
                "PreToolUse" to lint,
            )
            .inOrder()
        assertThat(session.printed).containsExactlyElementsIn(HELD.subList(13, 16)).inOrder()
        assertThat(session.layout.exists()).isFalse()
    }

    @Test
    fun `polls once a second for a minute before failing on an unreported layout`() {
        val session = session()
        session.replying = { _, command -> "".takeIf { "git status" in command.orEmpty() } }

        session.replay.layout()

        assertThat(session.pauses).isEqualTo(List(60) { Duration.ofSeconds(1) })
        assertThat(session.failed()).containsExactly(LAYOUT_NEVER_TOLD)
    }

    @Test
    fun `fails if a layout report misses an issue or the lint task gets no findings`() {
        val partly =
            session().also {
                it.replying =
                    { _, command -> told(LINTED.replace("DuplicateIds", "")).takeIf { "git status" in command.orEmpty() } }
            }
        val untold = session().also { it.replying = { name, command -> "".takeIf { name == "PreToolUse" && "lintDebug" in command.orEmpty() } } }

        partly.replay.layout()
        untold.replay.layout()

        assertThat(partly.failed()).containsExactly(LAYOUT_NEVER_TOLD)
        assertThat(untold.failed()).containsExactly(LINT_UNTOLD, LINT_STILL_NEEDED).inOrder()
    }

    @Test
    fun `fails if lint still reports a deleted layout`() {
        val session = session()
        session.replying = { name, command -> told("lintDebug:\n$LINTED").takeIf { name == "PreToolUse" && "lintDebug" in command.orEmpty() } }

        session.replay.layout()

        assertThat(session.failed()).containsExactly(LINT_STILL_NEEDED)
    }

    @Test
    fun `polls every second for 30 s before failing on a missing formatting warning`() {
        val session = session()
        session.replying = { _, command -> "".takeIf { "git status" in command.orEmpty() } }

        session.replay.unformatted()

        assertThat(session.pauses).isEqualTo(List(30) { Duration.ofSeconds(1) })
        assertThat(session.failed()).containsExactly(NEVER_TOLD)
    }

    @Test
    fun `fails if the formatting warning omits the format command`() {
        val session = session()
        session.replying = { _, command -> told("${Scratch.RELATIVE}\n$REWRITE").takeIf { "git status" in command.orEmpty() } }

        session.replay.unformatted()

        assertThat(session.pauses).hasSize(1)
        assertThat(session.failed()).containsExactly(NEVER_TOLD)
    }

    @Test
    fun `fails if format task advice says an unformatted file is clean`() {
        val session = session()
        session.replying = { name, command -> told(UNNEEDED).takeIf { name == "PreToolUse" && "spotlessApply" in command.orEmpty() } }

        session.replay.unformatted()

        assertThat(session.failed())
            .containsExactly(
                "FAIL  spotlessApply on an unformatted file is told that Spotless would rewrite it",
                "FAIL  and the command that formats the file",
            )
            .inOrder()
        assertThat(session.commands("PreToolUse").last()).isEqualTo("cd ${session.worktree} && ./gradlew :app:spotlessApply")
    }

    @Test
    fun `fails if format leaves the file unlike Spotless output and the format task is still needed`() {
        val session = session()
        session.printing = { "formatted ${Scratch.RELATIVE}\n" }

        session.replay.unformatted()

        assertThat(session.failed())
            .containsExactly(
                "FAIL  which rewrites the file as Spotless would",
                "FAIL  after which the agent is told spotlessApply was not needed",
            )
            .inOrder()
        assertThat(session.printed)
            .containsAtLeast("        formatted ${Scratch.RELATIVE}", "        Reply(effect=TOLD, text=spotlessApply:")
            .inOrder()
        assertThat(session.launched).containsExactly(listOf("format", session.path.toString()))
    }

    @Test
    fun `fails if format rewrites the file without reporting it`() {
        val session = session()
        session.printing = { "".also { session.path.writeText(Scratch.CLEAN) } }

        session.replay.unformatted()

        assertThat(session.failed()).containsExactly("FAIL  which rewrites the file as Spotless would")
    }

    @Test
    fun `runs the format task between the two requests`() {
        val session = session()

        session.replay.unformatted()

        val apply = "cd ${session.worktree} && ./gradlew :app:spotlessApply"
        assertThat(session.hooks.takeLast(3)).containsExactly("PreToolUse" to apply, "PostToolUse" to apply, "PreToolUse" to apply).inOrder()
    }

    @Test
    fun `reports the reason when the worker blocks stop`() {
        val session = session()
        session.events += List(3) { verdict("nothing found") } + List(4) { verdict("problems found") }
        session.replying = { _, _ -> """{"decision": "block", "reason": "Findings remain."}""" }

        session.replay.stop()

        assertThat(session.printed)
            .containsExactly("FAIL  a stop is not blocked once the file is clean", "        Findings remain.", HELD[22], HELD[23])
            .inOrder()
        assertThat(session.hooks).containsExactly("Stop" to null)
    }

    @Test
    fun `fails at stop with details of any command the worker denied or changed`() {
        val session = session()
        session.replying = { _, command -> DENIAL.takeIf { "python3" in command.orEmpty() } }

        session.replay.conflict()
        session.replay.stop()

        assertThat(session.printed.takeLast(4))
            .containsExactly(
                "FAIL  no reply refused or changed a command",
                "        [permissionDecision, permissionDecision]",
                "FAIL  the event log records what the analyzers found at each of the seven requests",
                "        []",
            )
            .inOrder()
    }

    @Test
    fun `fails with the logged verdicts unless three are clean and four report problems`() {
        val session = session()
        val asked = LoggedEvent(tasks = TasksAsked())
        session.events += listOf(verdict("problems found"), FAILED_ANALYSIS, verdict("nothing found"), asked)

        session.replay.stop()

        assertThat(session.printed.takeLast(2))
            .containsExactly(
                "FAIL  the event log records what the analyzers found at each of the seven requests",
                "        [nothing found, problems found]",
            )
            .inOrder()
    }
}
