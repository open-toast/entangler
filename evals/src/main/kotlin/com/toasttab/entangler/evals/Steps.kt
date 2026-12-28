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
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.refusal
import java.time.Duration
import kotlin.io.path.createDirectories

internal data class Step(
    val number: Int,
    val repeat: Int,
    val task: String,
    val arm: String,
)

internal data class StepNote(
    val at: Long,
    val step: Int,
    val arm: String,
    val edge: String,
    val task: String,
    val repeat: Int?,
) {
    override fun toString(): String =
        listOfNotNull(at, "step", step, arm, edge, task, repeat).joinToString(" ")

    companion object {
        fun parse(line: String): StepNote? {
            val words = line.trim().split(Regex("\\s+"))
            val at = words.first().toLongOrNull()
            val step = words.getOrNull(STEP)?.toIntOrNull()
            if (words.size < STEP_WORDS || at == null || step == null) {
                return null
            }
            return StepNote(at, step, words[ARM], words[EDGE], words[TASK], words.getOrNull(REPEAT)?.toIntOrNull())
        }
    }
}

internal class Steps(
    machine: Machine
) : ProjectCommand(machine, "steps") {
    private val first by option(help = "The first step to run").int().default(1)
    private val last by option(help = "The last step to run").int().default(Int.MAX_VALUE)

    override fun help(context: Context): String =
        """
        Runs the whole matrix a step at a time: one task in one arm on every stream at once, then the grading of that step.

        The order is breadth first: a task without entangler, the same task with it, then the next task, and all of that once
        per repeat. A step's sessions run side by side, one per stream. Grading starts only when every session of the step has
        ended, and the next step only when every grading has, so a session never shares the machine with a grading run and each
        step is measured under the load of its own sessions.

        Before the first step every stream's checkout is put back at the project's commit, and Gradle daemons that belong to
        the streams' Gradle user homes are stopped. The steps and their times go to `steps.log` in the project's var directory,
        and the machine's load to `load.log`.
        """.trimIndent()

    override fun run() {
        val project = project()
        project.variable.createDirectories()
        project.streams.values.forEach { reset(machine, project.worktree(it), project.base) }
        daemons(processes(machine), project.gradleHomes().map { it.toString() }).forEach { machine.run(listOf("kill", it), null) }
        machine.pause(SETTLING)
        val sampling =
            machine.every(SAMPLED) { record(project.variable.resolve("load.log"), "${machine.now().epochSecond} ${machine.load().fixed(2)}") }
        sampling.use {
            for (step in steps(project).filter { it.number in first..last }) {
                val note = { edge: String ->
                    val at = machine.now().epochSecond
                    record(project.variable.resolve("steps.log"), StepNote(at, step.number, step.arm, edge, step.task, step.repeat))
                }
                note("start")
                val exits = together(project, listOf("--tasks", step.task, "--arms", step.arm, "--defer-grading"))
                note("sessions-ended")
                val stopped = exits.filterValues { it != 0 }
                if (stopped.isNotEmpty()) {
                    throw refusal("step ${step.number} stopped: " + stopped.entries.joinToString(", ", "{", "}") { "'${it.key}': ${it.value}" })
                }
                together(project, listOf("--grade-pending"))
                note("graded")
            }
        }
    }

    private fun together(project: ProjectFile, words: List<String>): Map<String, Int> =
        project
            .streams
            .keys
            .associateWith { name ->
                val runner = listOf("project", "run", "--project", project.file.toAbsolutePath().toString(), "--stream", name)
                machine.again(runner + words, project.variable.resolve("stream-$name.log"))
            }.mapValues { it.value() }
}

internal fun steps(project: ProjectFile): List<Step> {
    val repeats = project.settings.number("repeats")?.toInt() ?: 1
    val each = (1..repeats).flatMap { repeat -> project.tasks.flatMap { task -> ARMS.map { arm -> Triple(repeat, task.need("id"), arm) } } }
    return each.mapIndexed { index, (repeat, task, arm) -> Step(index + 1, repeat, task, arm) }
}

private val ARMS = listOf("off", "on")
private val SETTLING = Duration.ofSeconds(3)
private val SAMPLED = Duration.ofSeconds(30)
private const val STEP_WORDS = 6
private const val STEP = 2
private const val ARM = 3
private const val EDGE = 4
private const val TASK = 5
private const val REPEAT = 6
