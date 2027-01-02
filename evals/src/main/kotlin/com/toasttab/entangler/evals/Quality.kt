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
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.math.abs

internal class Judging : OptionGroup() {
    val judge by option(help = "The Claude Code model that judges every change").required()
    val pass by option(help = "The number of this pass over the sessions. A second pass tells how much the judge disagrees with itself")
        .int()
        .default(1)
    val limit by option(help = "Judge at most this many changes").int()
    val home by option(help = "The Claude Code home to take the sign-in from, by default ~/.claude")
    val command by option(help = "Claude Code's own executable, by default claude")
}

internal class Change(
    val run: String,
    val prompt: String?,
    val diff: Path,
)

internal class ProjectQuality(
    machine: Machine
) : ProjectCommand(machine, "quality") {
    private val judging by Judging()
    private val checkouts by option("--checkout", help = CHECKOUT_HELP).path().multiple(required = true)

    override fun help(context: Context): String =
        """
        Has one model judge the quality of what each session in a project changed, from the task, the diff and the code.

        $JUDGED The diff is the `change.diff` the run saved for the session. It is applied to a directory named by --checkout
        while the judge reads there, and taken out again afterwards. Any plain copy of the project at the commit the sessions
        started from will do, with nothing in it that tells of an arm, a model or a check. One JSON line per judged change goes
        to `quality.jsonl` beside the project's results, and the report command adds a table from it.

        $REPEATED
        """.trimIndent()

    override fun run() {
        val project = project()
        if (!project.results.exists()) {
            throw refusal("no results at ${project.results}")
        }
        val prompts = project.tasks.associate { it.id to it.prompt.needed("prompt") }
        val changes =
            ran(rows<ResultRow>(project.results)).mapNotNull { row ->
                val diff = project.runs.resolve(row.run).resolve("change.diff")
                Change(row.run, prompts[row.task], diff).takeIf { diff.exists() }
            }
        val seats = checkouts.map { real(it) }
        seats.firstOrNull { !it.isDirectory() }?.let { throw refusal("no checkout at $it") }
        judge(machine, judging, project.quality, changes, seats) { echo(it) }
    }
}

internal fun applied(machine: Machine, checkout: Path, change: Change, judged: () -> QualityGrade): QualityGrade {
    if (change.diff.readText().isBlank()) {
        return judged()
    }
    val git = listOf("git", "-C", checkout.toString(), "apply")
    val apply = git + listOf("--whitespace=nowarn", change.diff.toString())
    machine.run(apply, null).orFail(apply)
    val grade = runCatching(judged)
    if (machine.run(git + listOf("-R", "--whitespace=nowarn", change.diff.toString()), null).status != 0) {
        throw refusal("stopped: could not take the change of ${change.run} out of $checkout again")
    }
    return grade.getOrThrow()
}

internal fun judge(machine: Machine, judging: Judging, grades: Path, changes: List<Change>, seats: List<Path>, print: (String) -> Unit) {
    val done = rows<QualityGrade>(grades).filter { it.pass == judging.pass }.map { it.run }.toSet()
    val pending = changes.filter { it.run !in done }.let { waiting -> judging.limit?.let { waiting.take(it) } ?: waiting }
    if (pending.isEmpty()) {
        return
    }
    @Suppress("ForbiddenMethodCall/systemTemp")
    val scratch = Files.createTempDirectory("judge")
    val pool = Executors.newFixedThreadPool(seats.size)
    val writing = Any()
    try {
        val home = harnessHome(scratch.resolve("home"), "claude", source("claude", judging.home, machine.home), "off")
        val environment = machine.environment + home
        val words = judgeWords(judging.command, judging.judge)
        val working =
            seats.mapIndexed { index, seat ->
                pool.submit {
                    for (change in pending.filterIndexed { place, _ -> place % seats.size == index }) {
                        try {
                            val line = applied(machine, seat, change) { grade(machine, judging, words, seat, environment, change) }
                            synchronized(writing) {
                                record(grades, line)
                                val cost = line.cost?.let(::dollars) ?: "n/a"
                                print("${change.run.padEnd(NAME_WIDTH)} overall ${line.overall}  $cost")
                            }
                        } catch (failed: IllegalStateException) {
                            synchronized(writing) { print("FAILED ${change.run}: ${failed.message.orEmpty().take(FAILURE_KEPT)}") }
                        }
                    }
                }
            }
        try {
            working.forEach { it.get() }
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        }
    } finally {
        pool.shutdownNow()
        deleteTree(scratch)
    }
}

internal fun judgeWords(command: String?, model: String): List<String> =
    listOf(command ?: "claude", "-p", "--model", model, "--tools", JUDGE_TOOLS, "--allowedTools", JUDGE_TOOLS, "--strict-mcp-config") +
        listOf("--system-prompt", RUBRIC + CHECKOUT_NOTE, "--output-format", "json")

internal fun judgeInput(prompt: String, diff: String): String =
    "TASK\n$prompt\n\nDIFF\n${diff.take(DIFF_LIMIT)}"

@Suppress("NoRawJson")
internal fun scores(reply: String): JsonObject {
    val found = if ("{" in reply && "}" in reply) reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1) else ""
    val scores =
        runCatching { Json.parseToJsonElement(found) }.getOrNull() as? JsonObject
            ?: error("no JSON object in the reply: ${reply.take(REPLY_KEPT)}")
    val whole = { key: String -> (scores[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull() }
    check(SCORED.all { whole(it) in SCALE }) { "score out of range: $scores" }
    return scores
}

internal fun qualityReport(rows: List<ResultRow>, grades: List<QualityGrade>): String {
    val sessions = rows.associateBy { it.run }
    val passes = grades.filter { it.run in sessions }.groupBy { it.pass }
    val first = passes[1].orEmpty()
    if (first.isEmpty()) {
        return ""
    }
    val cells =
        first.groupBy { grade ->
            val row = sessions.getValue(grade.run)
            short(row.model) to row.arm
        }
    val each =
        cells.toSortedMap(compareBy({ it.first }, { ARMS.keys.indexOf(it.second) })).map { (cell, group) ->
            listOf(cell.first, ARMS[cell.second] ?: cell.second, group.map(::score).average().fixed(1)) +
                (0..DIMENSIONS.size).map { place -> group.map { (it.dimensions + it.overall)[place] }.average().fixed(2) } +
                listOf(group.size, group.sumOf { it.suppressions })
        }
    val second = passes[2].orEmpty().associateBy { it.run }
    val twice = first.mapNotNull { grade -> second[grade.run]?.let { abs(score(grade) - score(it)) } }
    val disagreement =
        if (twice.isEmpty()) {
            emptyList()
        } else {
            val apart = twice.average().fixed(1)
            val over = "on average over ${twice.size} graded twice"
            listOf("", "Judge disagreement: a session's quality score differs by $apart between two passes, $over.")
        }
    return "\nQuality of each change, out of 100, and its parts from 1 to 5, as a model judged them from the task, the diff and the code:\n\n" +
        (tableLines(HEADER, each) + disagreement).joinToString("") { "$it\n" }
}

@Suppress("NoRawJson")
private fun grade(
    machine: Machine,
    judging: Judging,
    words: List<String>,
    code: Path,
    environment: Map<String, String>,
    change: Change,
): QualityGrade {
    val prompt = change.prompt ?: error("its task is not in the tasks file")
    val diff = change.diff.readText()
    val ran = machine.fed(words, code, environment, judgeInput(prompt, diff), JUDGE_LIMIT)
    check(ran.status == 0) { "the judge ended with ${ran.status}: ${ran.errors.takeLast(FAILURE_KEPT)}" }
    val reply =
        runCatching { Json.parseToJsonElement(ran.output) }.getOrNull() as? JsonObject
            ?: error("the judge did not print JSON: ${ran.output.take(REPLY_KEPT)}")
    val scores = scores(reply.text("result").orEmpty())
    val whole = { key: String -> scores.number(key)?.toInt() ?: 0 }
    return QualityGrade(
        run = change.run,
        pass = judging.pass,
        judge = judging.judge,
        access = "checkout",
        diffBytes = diff.length,
        truncated = diff.length > DIFF_LIMIT,
        cost = reply.number("total_cost_usd"),
        correctness = whole("correctness"),
        completeness = whole("completeness"),
        idiom = whole("idiom"),
        scope = whole("scope"),
        tests = whole("tests"),
        overall = whole("overall"),
        suppressions = whole("suppressions"),
        defect = scores.text("defect").orEmpty(),
        reason = scores.text("reason").orEmpty(),
    )
}

private fun score(grade: QualityGrade): Double =
    (grade.dimensions.average() - SCALE.first) / (SCALE.last - SCALE.first) * HUNDRED

internal const val QUALITY = "quality.jsonl"

internal const val DIFF_LIMIT = 400_000

internal const val CHECKOUT_NOTE =
    "\n\nThe working directory is a checkout of the codebase with this change applied. Before scoring, read what you need with your " +
        "tools: the changed files in full, the code they call, their callers, and neighboring code for the conventions in use. Do not " +
        "run anything and do not change any file."

internal val RUBRIC: String = Judging::class.java.getResource("rubric.txt")?.readText()?.trimEnd('\n') ?: error("no rubric")
private val DIMENSIONS = listOf("correctness", "completeness", "idiom", "scope", "tests")
private val SCORED = DIMENSIONS + "overall"
private val SCALE = 1..5
private val ARMS = mapOf("on" to "with", "off" to "without")
private val HEADER =
    listOf("Model", "Entangler", "Quality", "Correctness", "Completeness", "Idiom", "Scope", "Tests", "Overall", "Sessions graded") +
        listOf("Suppressions added")
private val JUDGE_LIMIT = Duration.ofMinutes(30)
private const val JUDGE_TOOLS = "Read,Grep,Glob"
private const val CHECKOUT_HELP =
    "A directory with the project's files at the commit the sessions started from. Each one given seats one judge at a time"
private const val JUDGED =
    "The judge is Claude Code on the model named by --judge, with an empty home that holds only the sign-in and tools that only\n" +
        "        read. It is given the task and the diff, and works in the code with the change applied. It is never told the arm, the\n" +
        "        model that wrote the change or what the checks said."
private const val REPEATED =
    "Judging costs model usage. A session already judged in the pass is skipped, so the command can be repeated."
private const val HUNDRED = 100.0
private const val NAME_WIDTH = 70
private const val FAILURE_KEPT = 200
private const val REPLY_KEPT = 200
