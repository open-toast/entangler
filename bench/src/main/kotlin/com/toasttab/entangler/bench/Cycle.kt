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
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.tableLines
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.readText

internal class Cycle(
    private val client: Client
) : CliktCommand(name = "cycle") {
    private val worktree by argument(help = "The worktree the files are in").path()
    private val files by filesOption()
    private val seconds by option(help = "How long to check").double().default(30.0)
    private val threads by option(help = "Threads checking at once").int().default(1)

    override fun help(context: Context): String =
        """
        A steady workload to profile: checks every file of a list in turn, back to back, with content the worker has not seen.

        With one thread every analysis runs alone, so a profile taken meanwhile shows each analyzer without contention. Prints
        each analyzer's time inside the analyzer per file and overall.
        """.trimIndent()

    override fun run() {
        val paths = client.sources(files, worktree)
        val contents = paths.associateWith { it.readText() }
        client.start()
        val salt = "${ProcessHandle.current().pid()} ${client.time.nanos()}"
        val inside = mutableMapOf<String, MutableMap<Path, MutableList<Double>>>()
        val wall = mutableListOf<Double>()
        val lock = Any()
        val deadline = client.time.nanos() + seconds(seconds).toNanos()
        val running =
            List(threads) { index ->
                thread {
                    var round = 0
                    while (client.time.nanos() < deadline) {
                        val path = paths[(index + round) % paths.size]
                        round++
                        val (elapsed, analyses) =
                            client.time.timed {
                                client.check(
                                    path,
                                    contents.getValue(path) + "\n// cycle $salt $index $round\n"
                                )
                            }
                        synchronized(lock) {
                            wall += elapsed
                            for (analysis in analyses) {
                                inside.getOrPut(analysis.analyzer) { mutableMapOf() }.getOrPut(path) { mutableListOf() } += analysis.inside
                            }
                        }
                    }
                }
            }
        running.forEach { it.join() }
        echo("${wall.size} checks in ${seconds.fixed(0)} s on $threads thread(s), wall p50 ${median(wall).fixed(0)} ms")
        cycleTable(paths, inside).forEach { echo(it) }
    }
}

internal fun <P> cycleTable(paths: List<P>, inside: Map<String, Map<P, List<Double>>>): List<String> =
    tableLines(
        listOf("Analyzer", "Median ms inside, all files", "By file"),
        ANALYZERS.filter { inside[it].orEmpty().values.any { times -> times.isNotEmpty() } }.map { analyzer ->
            val byFile = inside.getValue(analyzer)
            val each = paths.filter { it in byFile }.joinToString(", ") { median(byFile.getValue(it)).fixed(0) }
            listOf(analyzer, median(byFile.values.flatten()).fixed(1), each)
        },
    )
