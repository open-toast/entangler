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
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.fixed
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.io.path.name
import kotlin.io.path.readText

internal class Burst(
    private val client: Client
) : CliktCommand(name = "burst") {
    private val worktree by argument(help = "The worktree the files are in").path()
    private val probe by argument(help = "A file elsewhere in the worktree, relative to it")
    private val files by argument(help = "Files of one module, relative to the worktree").multiple(required = true)
    private val rounds by option(help = "Events to send").int().default(10)
    private val pauseMs by option(help = "The pause before each event").int().default(2000)
    private val skip by option(help = "Events at the start to leave out of the times").int().default(2)

    override fun help(context: Context): String =
        """
        One event that checks several files of one module at once, while another session checks a file elsewhere.

        Each round sends every module file at the same instant with a new trailing comment, and the probe file with them. Reports
        how long the whole event took, how long the probe took, and per analyzer the time from request to result and the time
        inside the analyzer. Findings are compared with those of each file checked alone.
        """.trimIndent()

    override fun run() {
        val paths = files.map { worktree.resolve(it) }
        val elsewhere = worktree.resolve(probe)
        val every = paths + listOf(elsewhere)
        val contents = every.associateWith { it.readText() }
        val salt = client.time.nanos().toString()
        val reference =
            every.associateWith { path ->
                client.check(path, contents.getValue(path) + "\n// alone a $salt\n")
                client.check(path, contents.getValue(path) + "\n// alone b $salt\n").verdicts()
            }
        val events = mutableListOf<Double>()
        val probes = mutableListOf<Double>()
        val total = mutableMapOf<String, MutableList<Double>>()
        val inside = mutableMapOf<String, MutableList<Double>>()
        val differences = mutableListOf<String>()
        repeat(rounds) { round ->
            client.time.pause(Duration.ofMillis(pauseMs.toLong()))
            val replies = ConcurrentHashMap<Path, Pair<Double, List<Analysis>>>()
            val threads =
                every.map { path ->
                    thread(start = false) {
                        replies[path] = client.time.timed { client.check(path, contents.getValue(path) + "\n// burst $salt $round\n") }
                    }
                }
            val began = client.time.nanos()
            threads.forEach { it.start() }
            threads.dropLast(1).forEach { it.join() }
            val event = client.time.millisSince(began)
            threads.last().join()
            for (path in every) {
                val got = replies.getValue(path).second.verdicts()
                if (got != reference.getValue(path)) {
                    differences += "round $round, ${path.name}: $got, alone ${reference.getValue(path)}"
                }
            }
            if (round >= skip) {
                events += event
                probes += replies.getValue(elsewhere).first
                for (analysis in paths.flatMap { replies.getValue(it).second }) {
                    total.getOrPut(analysis.analyzer) { mutableListOf() } += analysis.total
                    inside.getOrPut(analysis.analyzer) { mutableListOf() } += analysis.inside
                }
            }
        }
        echo("event of ${paths.size} files, ms p50 / p90: ${spread(events)}")
        echo("probe elsewhere, ms p50 / p90: ${spread(probes)}")
        ANALYZERS.filter { it in total }.forEach { echo(burstLine(it, total.getValue(it), inside.getValue(it))) }
        echo("differences from alone: ${differences.size}")
        differences.take(DIFFERENCES_SHOWN).forEach { echo("   $it") }
    }
}

internal fun burstLine(analyzer: String, total: List<Double>, inside: List<Double>): String =
    "${analyzer.padEnd(ANALYZER_WIDTH)} request to result ${spread(total)} (max ${total.max().fixed(0)}), inside ${spread(inside)}"

private const val DIFFERENCES_SHOWN = 4
private const val ANALYZER_WIDTH = 10
