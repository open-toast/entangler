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
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.client.tableRow
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.io.path.readText
import kotlin.random.Random

internal class Load(
    private val client: Client
) : CliktCommand(name = "load") {
    private val worktree by argument(help = "The worktree the files are in").path()
    private val files by filesOption()
    private val sessions by option(help = "Session counts, separated by commas, one row each")
        .int()
        .split(",")
        .default(listOf(1, 2, 4, 6, 8, 10))
    private val seconds by option(help = "How long each row runs").double().default(20.0)
    private val thinkMs by option(help = "The wait between a session's checks, or 0 for back to back").double().default(0.0)
    private val warmSeconds by option(help = "How long the unmeasured warm-up runs").double().default(40.0)
    private val aloneSeconds by option(help = "How long each file is checked alone").double().default(3.0)

    override fun help(context: Context): String =
        """
        Concurrent sessions: each one checks its own file with new content every round.

        Session i checks file i of the list. Files are read from the worktree and never written.

        1. Warm-up, unmeasured: the largest session count, back to back. Under 40 s the worker's JIT compiler is still catching
        up when measurement starts, which shows as a slow tail in the first row.

        2. Alone: each file is checked back to back with nothing else running, to learn what it costs without company.

        3. One table row per session count. With --think-ms, each session waits between checks for a random time around that
        value, and sessions start at random offsets, so they are not in step.

        Slowdown is a session's median wall time divided by the median for the same file alone, so it shows what company and
        think time cost whatever the mix of files. Processor time is what the worker used in the row divided by what the same
        checks used alone: near 1 while slowdown rises means checks are waiting, and rising with it means they are running
        slower.
        """.trimIndent()

    override fun run() {
        val load = Sessions(client, client.sources(files, worktree))
        val alone = load.prepare(sessions.max(), warmSeconds, aloneSeconds)
        if (aloneSeconds > 0) {
            echo("Alone, median wall ms per file: " + alone.wall.values.joinToString(", ") { it.fixed(0) })
            echo("Alone, processor ms per check: " + alone.processor.values.joinToString(", ") { (it * MILLIS_PER_SECOND).fixed(0) } + "\n")
        }
        tableLines(LEADING_COLUMNS + load.analyzers + TRAILING_COLUMNS, emptyList()).forEach { echo(it) }
        for (count in sessions) {
            val stage = load.stage(List(count) { it }, seconds(seconds), thinkMs)
            val memory = memoryOf(client.status())
            val cells = loadCells(count, stage, alone.wall, alone.processor, load.analyzers)
            echo(tableRow(cells + "${memory.used} / ${memory.metaspace} / ${client.resident()}"))
            stage.problems.mostCommon(PROBLEMS_SHOWN).forEach { (problem, times) -> echo("<!-- $times x $problem -->") }
        }
        echo("\nPer analyzer: p50 / p90 ms from request to result, with the p50 inside the analyzer in parentheses.")
    }
}

internal data class Stage(
    val wall: Map<Int, List<Double>>,
    val elapsed: Double,
    val cores: Double,
    val collecting: Double,
    val inside: Map<String, List<Double>>,
    val total: Map<String, List<Double>>,
    val problems: Map<String, Int>,
)

internal class Alone(
    val wall: Map<Int, Double>,
    val processor: Map<Int, Double>,
)

internal class Sessions(
    private val client: Client,
    private val paths: List<Path>,
) {
    private val contents = paths.associateWith { it.readText() }
    private val pid: String

    val analyzers: List<String>

    init {
        client.start()
        pid = client.pid()
        val wired = paths.flatMap { path -> client.check(path, contents.getValue(path)).map { it.analyzer } }
        analyzers = ANALYZERS.filter { it in wired }
    }

    fun stage(indexes: List<Int>, time: Duration, thinkMs: Double): Stage {
        val salt = "${ProcessHandle.current().pid()} ${client.time.nanos()}"
        val lock = Any()
        val wall = indexes.associateWith { mutableListOf<Double>() }
        val inside = mutableMapOf<String, MutableList<Double>>()
        val total = mutableMapOf<String, MutableList<Double>>()
        val problems = mutableMapOf<String, Int>()
        val gate = CountDownLatch(1)
        val deadline = AtomicLong(Long.MAX_VALUE)
        for (index in indexes) {
            val path = paths[index % paths.size]
            client.check(path, contents.getValue(path) + "\n// warm $salt\n")
        }
        val threads =
            indexes.map { index ->
                thread {
                    val path = paths[index % paths.size]
                    val pace = Random(index)
                    var round = 0
                    gate.await()
                    client.time.pause(millis(pace.nextDouble() * thinkMs))
                    while (client.time.nanos() < deadline.get()) {
                        round++
                        val content = contents.getValue(path) + "\n// load $salt $index $round\n"
                        val (elapsed, analyses) = client.time.timed { client.check(path, content) }
                        synchronized(lock) {
                            wall.getValue(index) += elapsed
                            for (analysis in analyses) {
                                inside.getOrPut(analysis.analyzer) { mutableListOf() } += analysis.inside
                                total.getOrPut(analysis.analyzer) { mutableListOf() } += analysis.total
                                if (analysis.outcome != "OK") {
                                    problems.count("${analysis.analyzer} ${analysis.outcome} ${analysis.note.orEmpty().take(NOTE_SHOWN)}")
                                }
                            }
                        }
                        client.time.pause(millis((THINK_LEAST + pace.nextDouble()) * thinkMs))
                    }
                }
            }
        val collecting = collectionMillisOf(client.status())
        val used = processorSeconds()
        val began = client.time.nanos()
        deadline.set(began + time.toNanos())
        gate.countDown()
        threads.forEach { it.join() }
        val elapsed = client.time.millisSince(began) / MILLIS_PER_SECOND
        return Stage(
            wall = wall,
            elapsed = elapsed,
            cores = (processorSeconds() - used) / elapsed,
            collecting = (collectionMillisOf(client.status()) - collecting) / (elapsed * MILLIS_PER_PERCENT_OF_SECOND),
            inside = inside,
            total = total,
            problems = problems,
        )
    }

    fun prepare(most: Int, warmSeconds: Double, aloneSeconds: Double): Alone {
        if (warmSeconds > 0) {
            stage(List(most) { it }, seconds(warmSeconds), 0.0)
        }
        val wall = mutableMapOf<Int, Double>()
        val processor = mutableMapOf<Int, Double>()
        if (aloneSeconds > 0) {
            for (index in 0 until most) {
                val stage = stage(listOf(index), seconds(aloneSeconds), 0.0)
                val checks = stage.wall.getValue(index)
                wall[index] = median(checks)
                processor[index] = if (checks.isEmpty()) 0.0 else stage.cores * stage.elapsed / checks.size
            }
        }
        return Alone(wall, processor)
    }

    private fun processorSeconds(): Double =
        processorSeconds(client.run(listOf("ps", "-o", "time=", "-p", pid)).output)
}

internal fun processorSeconds(printed: String): Double {
    val value = printed.trim()
    val days = value.substringBeforeLast("-", "").toIntOrNull() ?: 0
    val clock = value.substringAfterLast("-").split(":").fold(0.0) { seconds, part -> seconds * SIXTY + (part.toDoubleOrNull() ?: 0.0) }
    return clock + days * SECONDS_PER_DAY
}

internal fun loadCells(
    sessions: Int,
    stage: Stage,
    alone: Map<Int, Double>,
    aloneProcessor: Map<Int, Double>,
    analyzers: List<String>
): List<String> {
    val every = stage.wall.values.flatten()
    val slowdown =
        stage.wall.filter { (index, values) -> values.isNotEmpty() && (alone[index] ?: 0.0) != 0.0 }.map { (index, values) ->
            median(values) /
                alone.getValue(index)
        }
    val expected = stage.wall.entries.sumOf { (index, values) -> values.size * (aloneProcessor[index] ?: 0.0) }
    return listOf(
        sessions.toString(),
        (every.size / stage.elapsed).fixed(1),
        "${median(every).fixed(0)} / ${percentile(every, P90).fixed(0)} / ${percentile(every, P99).fixed(0)}",
        if (slowdown.isEmpty()) "" else "${median(slowdown).fixed(2)} / ${slowdown.max().fixed(2)}",
        if (expected == 0.0) "" else (stage.cores * stage.elapsed / expected).fixed(2),
    ) +
        analyzers.map { "${spread(stage.total[it].orEmpty())} (${median(stage.inside[it].orEmpty()).fixed(0)})" } +
        listOf(stage.cores.fixed(1), "${stage.collecting.fixed(1)}%")
}

private fun millis(value: Double): Duration =
    seconds(value / MILLIS_PER_SECOND)

private val LEADING_COLUMNS =
    listOf("Sessions", "Checks/s", "Wall p50 / p90 / p99 ms", "Slowdown, median / worst session", "Processor time against alone")
private val TRAILING_COLUMNS = listOf("CPU cores", "GC pauses", "Heap / metaspace / resident MB")
private const val NOTE_SHOWN = 60
private const val PROBLEMS_SHOWN = 5
private const val THINK_LEAST = 0.5
private const val MILLIS_PER_SECOND = 1000.0
private const val MILLIS_PER_PERCENT_OF_SECOND = 10
private const val SIXTY = 60
private const val SECONDS_PER_DAY = 86_400
