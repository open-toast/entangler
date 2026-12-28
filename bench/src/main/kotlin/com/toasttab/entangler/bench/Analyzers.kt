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
import com.toasttab.entangler.client.tableLines
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText

internal class Analyzers(
    private val client: Client
) : CliktCommand(name = "analyzers") {
    private val files by argument(help = "Files to check, of any kind and repository").path().multiple(required = true)
    private val label by option(help = "A name for the rows, in place of each file's repository directory")
    private val warmUp by option(help = "Unreported checks of each file, back to back, after its first").int().default(30)
    private val paused by option(help = "Reported checks of each file, each after a pause").int().default(6)
    private val pauseMs by option(help = "The pause before each reported check").int().default(2000)

    override fun help(context: Context): String =
        """
        What each analyzer costs on each kind of file: the time inside the analyzer for content it has not seen.

        Every check sends a file with a new trailing comment. Each file is checked once, which is its first check. Then each is
        checked --warm-up times back to back, which is not reported: 30 leaves the worker as one that has been in use for a while,
        with the code those files reach compiled by the JIT, and 2 leaves each file as one a session has just begun to edit. Once
        the worker's own warm-up is over, each file is checked with a pause before each check, as an agent has, and those are the
        response times. The files are only read.

        A file's analyzers are the ones its build wires for it, so files of several kinds and repositories can be given at once,
        and the table has a row for each analyzer of each kind of file in each repository. Restart the worker first for the first
        check to be the one that builds an analyzer's session.
        """.trimIndent()

    override fun run() {
        client.start()
        val paths = files.map { it.toRealPath() }
        val kinds = paths.groupingBy { kindOf(it) }.eachCount()
        val first = mutableMapOf<Series, MutableList<Double>>()
        val responses = mutableMapOf<Series, MutableList<Double>>()
        var unexpected = 0
        var number = 0

        fun checkEach(times: Int, pause: Duration, into: MutableMap<Series, MutableList<Double>>?) {
            for (path in paths) {
                val original = path.readText()
                val mark = if (path.name.endsWith(".toml")) "#" else "//"
                repeat(times) {
                    client.time.pause(pause)
                    number++
                    for (analysis in client.check(path, "$original\n$mark bench ${ProcessHandle.current().pid()} $number\n")) {
                        if (analysis.outcome != "OK" || analysis.cached) {
                            unexpected++
                            if (unexpected <= UNEXPECTED_SHOWN) {
                                echo("unexpected: $path $analysis", err = true)
                            }
                        } else if (into != null) {
                            into.getOrPut(Series(kindOf(path), analysis.analyzer)) { mutableListOf() } += analysis.inside
                        }
                    }
                }
            }
        }

        checkEach(1, Duration.ZERO, first)
        checkEach(warmUp, Duration.ZERO, null)
        client.settle()
        checkEach(paused, Duration.ofMillis(pauseMs.toLong()), responses)
        analyzerTable(kinds, first, responses).forEach { echo(it) }
        if (unexpected > 0) {
            echo("\n$unexpected analyses were not a fresh OK")
        }
    }

    private fun kindOf(path: Path): Kind =
        Kind(label ?: repository(path), if (path.extension.isEmpty()) "" else ".${path.extension}")
}

internal data class Kind(
    val project: String,
    val extension: String,
)

internal data class Series(
    val kind: Kind,
    val analyzer: String,
)

internal fun repository(path: Path): String =
    generateSequence(path.parent) { it.parent }.firstOrNull { it.resolve(".git").exists() }?.name.orEmpty()

internal fun analyzerTable(kinds: Map<Kind, Int>, first: Map<Series, List<Double>>, responses: Map<Series, List<Double>>): List<String> =
    tableLines(
        listOf("Project, kind of file", "Analyzer", "First check", "Response time (p50 / p90)"),
        kinds.flatMap { (kind, files) ->
            ANALYZERS.map { Series(kind, it) }.filter { it in responses }.map { series ->
                val of = "${kind.project} `${kind.extension}`, $files files"
                listOf(of, series.analyzer, "${median(first[series].orEmpty()).fixed(0)} ms", "${spread(responses.getValue(series), 1)} ms")
            }
        },
    )

private const val UNEXPECTED_SHOWN = 5
