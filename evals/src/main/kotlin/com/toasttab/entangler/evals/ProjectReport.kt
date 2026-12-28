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
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.table
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

internal class ProjectReport(
    machine: Machine
) : ProjectCommand(machine, "report") {

    override fun help(context: Context): String =
        "Tables from a project's results: per model and level with and without entangler, the graded checks, each step, and the quality grades."

    override fun run() {
        val project = project()
        if (!project.results.exists()) {
            throw refusal("no results at ${project.results}")
        }
        val rows = ran(rows<ResultRow>(project.results))
        val quality = qualityReport(rows, rows(project.quality))
        echo(projectReport(rows, rows(project.grades), project.variable) + quality, trailingNewline = false)
    }
}

internal fun projectReport(rows: List<ResultRow>, grades: List<Grade>, variable: Path): String {
    val graded = grades.associateBy { it.run }
    val sessions = rows.map { Session(it, graded[it.run], variable.resolve("runs").resolve(it.run)) }
    val cells = sessions.groupBy { Triple(it.model, it.level, it.arm) }
    val models = sessions.map { it.model }.toSortedSet()
    val each =
        models.flatMap { model -> LEVELS.map { model to it } }.mapNotNull { (model, level) ->
            val pair = ARMS.map { cells[Triple(model, level, it.first)].orEmpty() }
            val both = { places: Int, unit: String, key: (Session) -> Double? ->
                pair.joinToString(" / ") { group -> middle(group, key)?.let { it.fixed(places) + unit } ?: "n/a" }
            }
            val row =
                listOf(
                    short(model),
                    level,
                    pair.joinToString(" / ") { group -> middle(group) { it.row.cost }?.let(::dollars) ?: "n/a" },
                    both(1, " min") { it.seconds / MINUTE },
                    both(1, " min") { it.gradleSeconds / MINUTE },
                    both(0, "") { it.row.gradleRuns.toDouble() },
                    both(0, "") { it.static.size.toDouble() },
                    both(1, " min") { session -> session.static.sumOf { it.seconds } / MINUTE },
                    both(2, " M") { session -> session.tokens.values.sum() / MILLION },
                    both(0, " k") { it.uncached / THOUSAND },
                    pair.joinToString(" / ") { clean(it) },
                    pair.joinToString(" / ") { group -> group.count { it.baselined }.toString() },
                )
            row.takeIf { pair.any { it.isNotEmpty() } }
        }
    val names = listOf("shape") + sessions.flatMap { it.checks.keys }.toSortedSet()
    val failed =
        ARMS.map { (arm, label) ->
            val mine = sessions.filter { it.arm == arm && it.graded }
            listOf(label, mine.size) + names.map { name -> mine.count { if (name == "shape") !it.shapePasses else it.fails(name) } }
        }
    val inside =
        models.flatMap { model -> LEVELS.map { model to it } }.mapNotNull { (model, level) ->
            val group = cells[Triple(model, level, "on")].orEmpty().mapNotNull { it.row.entangler }
            val of = { measure: (InHooks) -> Number -> median(group.map { measure(it).toDouble() }) }
            if (group.isEmpty()) {
                null
            } else {
                listOf(
                    short(model),
                    level,
                    of { it.hookSeconds }.fixed(1) + " s",
                    "${of { it.analyses }.fixed(0)} (${of { it.analysesCached }.fixed(0)})",
                    of { it.findingsTold }.fixed(0),
                    of { it.stopsHeld }.fixed(0),
                )
            }
        }
    return "Per model and level, median session, with / without entangler:\n\n" +
        table(EACH, each) +
        "Which graded check failed, sessions with / without entangler:\n\n" +
        table(listOf("Entangler", "Graded sessions") + names, failed) +
        "What entangler did in its sessions, median per session:\n\n" +
        table(INSIDE, inside) +
        "Each step, all streams at once:\n\n" +
        table(STEPS, steps(sessions, lines(variable.resolve("steps.log")), lines(variable.resolve("load.log")))) +
        "${sessions.size} sessions, ${dollars(spent(rows))} in all.\n"
}

private class Session(
    val row: ResultRow,
    grade: Grade?,
    directory: Path
) {
    val model = row.model
    val level = row.level
    val arm = row.arm
    val task = row.task
    val graded = grade != null || row.passes != null
    val passes = grade?.passes ?: row.passes ?: false
    val shapePasses = grade?.shapePasses ?: row.shapePasses ?: false
    val checks = grade?.checks ?: row.checks.orEmpty()
    val seconds = row.seconds
    val gradleSeconds = row.gradleSeconds
    val tokens = row.tokens.mapValues { it.value.toDouble() }
    val uncached = (tokens["input"] ?: 0.0) + (tokens["cache_write"] ?: 0.0) + (tokens["output"] ?: 0.0)
    val started = row.run.substringAfterLast("-").toLong()

    val baselined: Boolean by lazy {
        var inside = false
        lines(directory.resolve("change.diff")).any { line ->
            if (line.startsWith("diff --git")) {
                inside = "baseline" in line.lowercase()
            }
            inside && line.startsWith("+") && !line.startsWith("+++") && line.drop(1).isNotBlank()
        }
    }

    val static: List<Shell> by lazy {
        usage(row.harness, readTranscript(directory.resolve("transcript.jsonl"))).gradle.filter {
            STATIC.containsMatchIn(it.command)
        }
    }

    fun fails(check: String): Boolean =
        checks[check]?.passes == false
}

private fun steps(sessions: List<Session>, log: List<String>, samples: List<String>): List<List<Any>> {
    val begun = log.mapNotNull { StepNote.parse(it) }.filter { it.edge == "start" }.associateBy { it.step }
    val load = samples.map { it.trim().split(Regex("\\s+")) }.map { it[0].toLong() to it[1].toDouble() }
    return begun.toSortedMap().mapNotNull { (step, start) ->
        val again = begun.filter { (number, other) -> number > step && other.arm == start.arm && other.task == start.task }.values.map { it.at }
        val until = again.minOrNull() ?: Long.MAX_VALUE
        val inside = sessions.filter { it.arm == start.arm && it.task == start.task && it.started in start.at until until }
        if (inside.isEmpty()) {
            null
        } else {
            val ended = inside.maxOf { it.started + it.seconds }
            val during = load.filter { (moment, _) -> moment >= start.at && moment <= ended }.map { it.second }
            listOf(
                step,
                start.task,
                ARMS.toMap().getValue(start.arm),
                inside.size,
                ((ended - start.at) / MINUTE).fixed(1) + " min",
                (inside.sumOf { it.seconds } / MINUTE).fixed(0) + " min",
                (inside.sumOf { it.gradleSeconds } / MINUTE).fixed(0) + " min",
                dollars(inside.sumOf { it.row.cost ?: 0.0 }),
                if (during.isEmpty()) "n/a" else during.average().fixed(0),
                clean(inside),
            )
        }
    }
}

private fun lines(file: Path): List<String> =
    if (file.exists()) file.toFile().readLines(Charsets.ISO_8859_1) else emptyList()

internal fun short(model: String): String =
    model.split(Regex("claude-|gpt-")).last()

private fun middle(group: List<Session>, key: (Session) -> Double?): Double? =
    group.map(key).takeIf { it.isNotEmpty() && null !in it }?.let { median(it.filterNotNull()) }

private fun clean(group: List<Session>): String =
    "${group.count { it.passes && !it.baselined }} of ${group.count { it.graded }}"

private val LEVELS = listOf("easy", "medium", "heavy")
private val ARMS = listOf("on" to "with", "off" to "without")
private val STATIC = Regex("gradlew?\\b[^;&|\\n]*?[:\\s{,](detekt\\w*|\\w*[lL]int\\w*|spotless\\w*|formatKotlin)\\b")
private val EACH =
    listOf("Model", "Level", "Cost", "Runtime", "In Gradle", "Gradle runs", "Static-analysis Gradle runs", "Time in them", "Tokens") +
        listOf("Uncached tokens", "Passes every check", "Added to a baseline")
private val INSIDE = listOf("Model", "Level", "In hooks", "Analyses (from memory)", "Findings told", "Turns held")
private val STEPS =
    listOf("Step", "Task", "Entangler", "Sessions", "Wall time", "Summed session time", "Summed Gradle time", "Cost", "Mean load") +
        listOf("Passes every check")
private const val MINUTE = 60.0
private const val MILLION = 1e6
private const val THOUSAND = 1e3
