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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.hookEvent
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.client.tableRow
import java.time.Duration
import kotlin.io.path.readText

internal class Idle(
    private val client: Client
) : CliktCommand(name = "idle") {
    private val files by argument(help = "Files in one worktree").path().multiple(required = true)
    private val gaps by option(help = "Seconds of idleness to measure after, separated by commas")
        .split(",")
        .default(listOf("0", "2", "10", "70", "150"))
    private val rounds by option(help = "Times to wait each gap and check").int().default(3)
    private val collections by option(help = "Full collections to run over each gap").int().default(0)
    private val hooks by option(help = "Seconds between events after a shell command during each gap, or 0 for none").double().default(0.0)
    private val warm by option(help = "Checks of every file before the first gap").int().default(4)
    private val settle by option(help = "Checks of every file, back to back, after each measured one").int().default(3)

    override fun help(context: Context): String =
        """
        Sessions that pause between edits: what a check costs after the worker has been idle.

        After a warm-up, waits each gap and then checks each file once with new content, 2 s apart, followed by --settle passes
        back to back. With --collections N, runs N full collections spread over each gap, which drops softly referenced caches
        the way a long idle period does. With --hooks S, the event after a shell command arrives every S seconds of each gap, as
        it does while an agent runs commands and edits nothing. The last column is how much compiled code the JVM held when the
        gap ended. The files on disk are only read.
        """.trimIndent()

    override fun run() {
        val paths = files.map { it.toAbsolutePath().normalize() }
        val originals = paths.associateWith { it.readText() }
        client.start()
        val pid = client.pid()
        val jcmd = client.jdkTools().resolve("jcmd").toString()
        val worktree = client.run(listOf("git", "-C", paths.first().parent.toString(), "rev-parse", "--show-toplevel")).output.trim()
        var counter = 0

        fun sweep(between: Duration): Pair<List<Double>, Map<String, List<Double>>> {
            val checks =
                paths.mapIndexed { index, path ->
                    if (index > 0) {
                        client.time.pause(between)
                    }
                    counter++
                    client.time.timed { client.check(path, originals.getValue(path) + "\n// idle ${ProcessHandle.current().pid()} $counter\n") }
                }
            return checks.map { it.first } to checks.flatMap { it.second }.groupBy({ it.analyzer }, { it.inside })
        }

        fun act(action: Action) {
            when (action) {
                Action.COLLECT -> client.run(listOf(jcmd, pid, "GC.run"))
                Action.SHELL -> client.post(hookEvent("bench-idle-${ProcessHandle.current().pid()}", worktree, "PostToolUse", "ls"))
            }
        }

        repeat(warm) { sweep(Duration.ZERO) }
        client.settle()
        val analyzers = client.analyzers(paths.first(), originals.getValue(paths.first()))
        tableLines(listOf("Idle before the checks", "Wall ms (p50 / p90)") + analyzers + "Compiled code", emptyList()).forEach { echo(it) }
        for (gap in gaps.map { it.toDouble() }) {
            val walls = mutableListOf<Double>()
            val inside = mutableMapOf<String, MutableList<Double>>()
            var code = 0
            repeat(rounds) {
                val began = client.time.nanos()
                for ((at, action) in moments(gap, collections, hooks)) {
                    client.time.pause(seconds(at).minusNanos(client.time.nanos() - began))
                    act(action)
                }
                client.time.pause(seconds(gap).minusNanos(client.time.nanos() - began))
                code = compiledMegabytes(client.run(listOf(jcmd, pid, "Compiler.codecache")).output)
                val (measured, run) = sweep(BETWEEN_CHECKS)
                walls += measured
                run.forEach { (analyzer, values) -> inside.getOrPut(analyzer) { mutableListOf() } += values }
                repeat(settle) { sweep(Duration.ZERO) }
            }
            echo(idleRow(gap, walls, inside, analyzers, code))
        }
        val memory = memoryOf(client.status())
        echo("")
        echo(
            "Analyzers: ms inside the analyzer, p50 / p90. " +
                "Heap ${memory.used} MB used of ${memory.committed} MB committed, resident ${client.resident()} MB."
        )
    }
}

internal enum class Action { COLLECT, SHELL }

internal fun moments(gap: Double, collections: Int, hooks: Double): List<Pair<Double, Action>> {
    val collecting = List(collections) { index -> gap * (index + 1) / (collections + 1) to Action.COLLECT }
    val shells = if (hooks > 0) List((gap / hooks).toInt()) { index -> (index + 1) * hooks to Action.SHELL } else emptyList()
    return (collecting + shells).sortedBy { it.first }
}

internal fun compiledMegabytes(printed: String): Int =
    CODE_CACHE.find(printed)?.let { it.groupValues[1].toInt() / KB_PER_MB } ?: 0

internal fun idleRow(gap: Double, walls: List<Double>, inside: Map<String, List<Double>>, analyzers: List<String>, code: Int): String {
    val idle = if (gap == gap.toLong().toDouble()) gap.toLong().toString() else gap.toString()
    val cells = listOf("$idle s", spread(walls)) + analyzers.map { spread(inside[it].orEmpty()) } + "$code MB"
    return tableRow(cells)
}

private val CODE_CACHE = Regex("CodeCache: size=\\d+Kb, used=(\\d+)Kb")
private val BETWEEN_CHECKS = Duration.ofSeconds(2)
