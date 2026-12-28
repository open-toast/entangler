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
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.random.Random

internal class Consistency(
    private val client: Client
) : CliktCommand(name = "consistency") {
    private val worktree by argument(help = "The worktree the files are in").path()
    private val files by filesOption()
    private val threads by option(help = "Sessions checking at once").int().default(10)
    private val seconds by option(help = "How long they check").double().default(60.0)

    override fun help(context: Context): String =
        """
        Checks that analyses give the same findings when many run at once as when each runs alone.

        Each file is first checked alone, twice, to get its reference findings. Then the threads check random files at the same
        time and every result is compared with the reference. Content differs from the file only in a trailing comment, so the
        cache never answers. Files are read from the worktree and never written. Exits 1 on any difference.

        Start the worker with a low ENTANGLER_SESSIONS to make sessions open and close while others are in use.
        """.trimIndent()

    override fun run() {
        val paths = client.sources(files, worktree)
        val contents = paths.associateWith { it.readText() }
        client.start()
        val counter = AtomicInteger()
        val notes = ConcurrentHashMap<Pair<Path, String>, String>()

        fun results(path: Path): Map<String, Verdict> {
            val nonce = "%08x%08x".format(ProcessHandle.current().pid(), counter.incrementAndGet())
            val analyses = client.check(path, contents.getValue(path) + "\n// consistency $nonce\n")
            analyses.filter { it.outcome != "OK" }.forEach { notes[path to it.analyzer] = "${it.outcome} ${it.note.orEmpty()}" }
            return analyses.verdicts()
        }

        val alone = paths.associateWith { results(it) to results(it) }
        val reference = alone.filterValues { (first, second) -> first == second }.mapValues { it.value.first }.toSortedMap()
        val unstable = paths.size - reference.size
        echo(referenceLine(reference.values, unstable))
        for ((key, note) in notes.toSortedMap(compareBy({ it.first }, { it.second }))) {
            echo("  not OK: ${key.first.relativeTo(worktree)} ${key.second}: ${note.take(NOTE_SHOWN)}")
        }

        val stable = reference.keys.toList()
        val lock = Any()
        var checks = 0
        var analyses = 0
        val differences = mutableListOf<String>()
        val deadline = client.time.nanos() + seconds(seconds).toNanos()
        val sessions =
            List(threads) { seed ->
                thread {
                    val chooser = Random(seed)
                    while (stable.isNotEmpty() && client.time.nanos() < deadline) {
                        val path = stable.random(chooser)
                        val got = results(path)
                        synchronized(lock) {
                            checks++
                            analyses += got.size
                            for ((analyzer, expected) in reference.getValue(path)) {
                                if (got[analyzer] != expected) {
                                    val shown = listOf(expected, got[analyzer]).map { it.toString().take(VERDICT_SHOWN) }
                                    differences +=
                                        "  ${path.relativeTo(worktree)} $analyzer\n    alone:      ${shown[0]}\n    concurrent: ${shown[1]}"
                                }
                            }
                        }
                    }
                }
            }
        sessions.forEach { it.join() }
        echo("concurrent: $threads threads, $checks checks, $analyses analyses, ${differences.size} differences")
        differences.take(DIFFERENCES_SHOWN).forEach { echo(it) }
        if (differences.isNotEmpty() || unstable > 0) {
            throw ProgramResult(1)
        }
    }
}

internal fun referenceLine(reference: Collection<Map<String, Verdict>>, unstable: Int): String {
    val verdicts = reference.flatMap { it.values }
    val withFindings = reference.count { file -> file.values.any { it.found.isNotEmpty() } }
    val notOk = verdicts.count { it.outcome != "OK" }
    return "reference: ${reference.size} files, $withFindings with findings, ${verdicts.sumOf { it.found.size }} findings, " +
        "$notOk analyses not OK, $unstable files differ between two runs alone"
}

private const val NOTE_SHOWN = 200
private const val VERDICT_SHOWN = 300
private const val DIFFERENCES_SHOWN = 10
