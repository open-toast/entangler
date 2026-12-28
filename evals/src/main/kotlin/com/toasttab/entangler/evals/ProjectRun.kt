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

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.toasttab.entangler.client.GRADLE
import com.toasttab.entangler.client.orFail
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class ProjectRun(
    machine: Machine,
    private val places: Places
) : ProjectCommand(machine, "run") {
    private val stream by option(help = "The stream whose checkout, harness and model to use").required()
    private val tasks by option(help = "Only the tasks with these ids, separated by commas").split(",")
    private val arms by option(help = "The arms to run, separated by commas: off, and on with entangler's hooks")
        .choice("off", "on")
        .split(",")
        .default(listOf("off", "on"))
    private val repeats by option(help = "How many times to run the tasks").int().default(1)
    private val gradeOnly by option(help = "Grade the project's commit for each task, with no session").flag()
    private val deferGrading by option(help = "Save each session's change to grade later").flag()
    private val gradePending by option(help = "Grade the changes that were saved").flag()

    override fun help(context: Context): String =
        """
        Runs tasks in a real Gradle project, as it is, in agent sessions with and without entangler, in one checkout.

        The project file names the commit every session starts from, the tasks, the Gradle tasks that grade a change, and the
        streams: one checkout, harness and model each.

        Each session starts from that commit in the stream's checkout, with the repository's own agent instructions, and an
        empty harness home that holds only the sign-in, plus entangler's hooks in the `on` arm. The prompt is the task followed
        by the project's closing text, the same in both arms. The session cannot push or reach GitHub. Afterwards the change is
        graded with the project's own Gradle tasks, each timed. With --defer-grading the change is only saved, and
        --grade-pending grades the saved changes later, so that grading does not run beside other sessions.
        """.trimIndent()

    override fun run() {
        val project = project()
        val stream = project.stream(stream)
        val worktree = project.worktree(stream)
        val environment = machine.environment + project.gradle(stream)
        val wanted = project.tasks.filter { tasks?.contains(it.id) != false }
        project.runs.createDirectories()
        if (gradePending) {
            gradePending(machine, project, stream, worktree, environment, ::echo)
            return
        }
        if (gradeOnly) {
            for (task in wanted) {
                reset(machine, worktree, project.base)
                val checks = grade(machine, project, worktree, environment, task, tests(worktree, task)).checks
                echo("${task.id} " + line(checks.mapValues { (_, check) -> check.copy(note = check.note.takeLast(BRIEF_NOTE)) }))
            }
            return
        }
        val cap = project.settings.cap ?: DEFAULT_CAP
        repeat(repeats) {
            for (task in wanted) {
                for (arm in arms) {
                    refuseSpent(project.results, cap)
                    session(project, stream, worktree, task, arm)
                }
            }
        }
        reset(machine, worktree, project.base)
    }

    private fun session(project: ProjectFile, stream: Stream, worktree: Path, task: Task, arm: String) {
        val harness = project.harness(stream)
        val model = stream.model.needed("model")
        val name = runName(task.id, harness.name, model, arm, machine.now())
        val directory = project.runs.resolve(name)
        directory.resolve("gh").createDirectories()
        reset(machine, worktree, project.base)
        val before = tests(worktree, task)
        val home = directory.resolve("home")
        val given =
            machine.environment + project.gradle(stream) + offline(directory) +
                harnessHome(home, harness.name, source(harness.name, stream.home, machine.home), arm)
        val environment = given - (WITHHELD + project.settings.withheld).toSet()
        val sandbox = if (project.settings.codexFullAccess) "danger-full-access" else WORKSPACE
        val words =
            words(harness, model, task.prompt.needed("prompt") + project.closing, worktree.toString(), machine.home, PROJECT_TOOLS, sandbox)
        val limit = Duration.ofSeconds(project.settings.timeout?.toLong() ?: DEFAULT_TIMEOUT)
        val finished = attend(machine, places.rates, harness.name, model, directory, words, worktree, environment, limit)
        val ended = finished.ended
        val usage = finished.usage
        machine.run(listOf("git", "-C", worktree.toString(), "add", "--all", "--intent-to-add"), null)
        directory
            .resolve(
                "change.diff"
            )
            .writeText(machine.run(listOf("git", "-C", worktree.toString(), "diff", "--binary", project.base), null).output)
        val grade = if (deferGrading) null else grade(machine, project, worktree, environment, task, before)
        val row =
            ResultRow(
                run = name,
                stream = stream.name,
                task = task.id,
                level = task.level.needed("level"),
                kind = task.kind,
                harness = harness.name,
                model = model,
                arm = arm,
                seconds = rounded(ended.seconds, 1),
                cost = finished.cost,
                tokens = usage.tokens,
                turns = usage.turns,
                shells = usage.shells,
                gradleRuns = usage.gradle.size,
                gradleSeconds = rounded(usage.gradle.sumOf { it.seconds }, 1),
                gradleCommands = usage.gradle.map { it.command.takeLast(COMMAND_KEPT) },
                exit = ended.exit,
                errors = if (ended.exit != 0) ended.errors else "",
                ran = usage.turns > 0,
                deferred = if (grade == null) true else null,
                shapePasses = grade?.shapePasses,
                shapeNote = grade?.shapeNote,
                testsBefore = if (grade == null) before else grade.testsBefore,
                testsAfter = grade?.testsAfter,
                filesChanged = grade?.filesChanged,
                checks = grade?.checks,
                passes = grade?.passes,
                entangler = if (arm == "on") inHooks(hookEvents(places, ended.events)) else null,
            )
        record(project.results, row)
        echo("${name.padEnd(NAME_WIDTH)} ${finished.took}  ${finished.gradle}  ${if (grade == null) "to grade" else verdict(grade)}")
    }
}

internal fun reset(machine: Machine, worktree: Path, base: String) {
    listOf(listOf("reset", "--quiet", "--hard", base), listOf("clean", "--quiet", "-fd")).forEach {
        val command = listOf("git", "-C", worktree.toString()) + it
        machine.run(command, null).orFail(command)
    }
}

internal fun tests(worktree: Path, task: Task): Int =
    task.tests.flatMap { sources(worktree, it) }.sumOf { TEST.findAll(it.readText()).count() }

internal fun shape(worktree: Path, task: Task): Pair<Boolean, ShapeNote> {
    val found = { pair: List<String> -> sources(worktree, pair[0]).any { Regex(pair[1]).containsMatchIn(it.readText()) } }
    val missing = task.mustMatch.filterNot(found).map { it[1] }
    val present = task.mustNotMatch.filter(found).map { it[1] }
    val kept = task.mustBeGone.filter { worktree.resolve(it).exists() }
    return (missing.isEmpty() && present.isEmpty() && kept.isEmpty()) to ShapeNote(missing, present, kept)
}

internal fun grade(machine: Machine, project: ProjectFile, worktree: Path, environment: Map<String, String>, task: Task, before: Int): Grade {
    val (shaped, note) = shape(worktree, task)
    val after = tests(worktree, task)
    val changed = machine.run(listOf("git", "-C", worktree.toString(), "status", "--porcelain", "--untracked-files=all"), null).output.lines()
    val checks =
        project.checks(task).filter { it.second.isNotEmpty() }.associate { (name, tasks) ->
            val command = GRADLE + listOf("--continue", "--no-watch-fs") + tasks
            val first = machine.timed(command, worktree, environment, GRADLE_LIMIT)
            val ran =
                if (first.code != 0 && first.seconds < TOO_SOON) {
                    machine.pause(BEFORE_AGAIN)
                    machine.timed(command, worktree, environment, GRADLE_LIMIT)
                } else {
                    first
                }
            name to Check(ran.code == 0, rounded(ran.seconds, 1), failed(ran.output), if (ran.code == 0) "" else ran.output.takeLast(NOTE_KEPT))
        }
    return Grade(shaped, note, before, after, changed.count { it.isNotEmpty() }, checks, shaped && checks.values.all { it.passes })
}

internal fun gradePending(
    machine: Machine,
    project: ProjectFile,
    stream: Stream,
    worktree: Path,
    environment: Map<String, String>,
    print: (String) -> Unit,
) {
    val graded = rows<Grade>(project.grades).mapNotNull { it.run }.toSet()
    val pending = rows<ResultRow>(project.results).filter { it.run !in graded && it.stream == stream.name && it.deferred == true }
    for (row in pending) {
        val task = project.tasks.first { it.id == row.task }
        val diff = project.runs.resolve(row.run).resolve("change.diff")
        reset(machine, worktree, project.base)
        val applied = machine.run(listOf("git", "-C", worktree.toString(), "apply", "--binary", "--whitespace=nowarn", diff.toString()), null)
        if (applied.status == 0 || diff.readText().isBlank()) {
            val grade = grade(machine, project, worktree, environment, task, row.testsBefore ?: 0).copy(run = row.run)
            record(project.grades, grade)
            print("graded ${row.run.padEnd(NAME_WIDTH)} ${verdict(grade)}")
        } else {
            record(project.grades, Unapplied(false, applied.errors.takeLast(ERROR_KEPT), emptyMap(), false, row.run))
            print("graded ${row.run.padEnd(NAME_WIDTH)} FAILS shape")
        }
    }
    reset(machine, worktree, project.base)
}

internal fun failed(output: String): List<String> =
    FAILED.findAll(output).map { it.groupValues[1] }.toSortedSet().toList()

private fun verdict(graded: Grade): String =
    if (graded.passes) "passes" else "FAILS " + graded.failing().joinToString(",")

private fun offline(directory: Path): Map<String, String> =
    mapOf(
        "GIT_CONFIG_COUNT" to "1",
        "GIT_CONFIG_KEY_0" to "remote.origin.pushurl",
        "GIT_CONFIG_VALUE_0" to "/dev/null/pushing-is-off-in-evals",
        "GH_CONFIG_DIR" to directory.resolve("gh").toString(),
    )

private fun sources(worktree: Path, path: String): List<Path> {
    val whole = worktree.resolve(path)
    if (whole.isRegularFile()) {
        return listOf(whole)
    }
    return if (whole.exists()) {
        Files.walk(whole).use { files ->
            files.filter { it.isRegularFile() && it.extension in SOURCES }.toList()
        }
    } else {
        emptyList()
    }
}

private val TEST = Regex("^\\s*@(Test|ParameterizedTest)\\b", RegexOption.MULTILINE)
private val FAILED = Regex("Execution failed for task '([^']+)'")
private val WITHHELD = listOf("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN")
private val SOURCES = setOf("kt", "java")
private val GRADLE_LIMIT = Duration.ofHours(2)
private val BEFORE_AGAIN = Duration.ofSeconds(20)
private const val TOO_SOON = 5
private const val DEFAULT_TIMEOUT = 3600L
private const val NAME_WIDTH = 70
private const val PROJECT_TOOLS = "$TOOLS,Skill,Agent,TodoWrite"
private const val COMMAND_KEPT = 300
private const val NOTE_KEPT = 1500
private const val BRIEF_NOTE = 300
private const val ERROR_KEPT = 500
