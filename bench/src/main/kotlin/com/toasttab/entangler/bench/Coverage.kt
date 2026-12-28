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
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.tableLines
import kotlin.random.Random

internal class Coverage(
    private val client: Client
) : CliktCommand(name = "coverage") {
    private val worktree by argument(help = "The worktree to sample").path()
    private val perSet by option(help = "Files to sample from each source set").int().default(120)
    private val sets by option(help = "Source sets, separated by commas")
        .split(",")
        .default(listOf("main", "test", "testFixtures", "androidTest"))
    private val seed by option(help = "The seed of the sample").int().default(7)
    private val exclude by option(help = "Path prefixes to leave out, separated by commas").split(",").default(emptyList())
    private val batch by option(help = "Files to send in one check").int().default(30)

    override fun help(context: Context): String =
        """
        How each analyzer fares on a sample of files from every source set: OK, DEGRADED, SKIPPED or FAILED, with the reasons.

        Samples tracked Kotlin files under src/<source set>/ and sends them through `bin/entangle check`.
        """.trimIndent()

    override fun run() {
        val launcher = client.installation.launcher.toString()
        val listing = listOf("git", "-C", worktree.toString(), "ls-files", "*.kt")
        val tracked = client.run(listing).orFail(listing).split("\n")
        val bySet = bySourceSet(tracked, exclude.filter { it.isNotEmpty() })
        val tally = Tally()
        for (sourceSet in sets) {
            val files = bySet[sourceSet].orEmpty()
            val sample = files.shuffled(Random(seed)).take(perSet)
            for (chunk in sample.chunked(batch)) {
                tally.add(sourceSet, client.run(listOf(launcher, "check") + chunk, worktree).output)
            }
            echo("$sourceSet: ${sample.size} of ${files.size} files")
        }
        echo("")
        tally.report(sets).forEach { echo(it) }
    }
}

internal class Tally {
    private val outcomes = mutableMapOf<Triple<String, String, String>, Int>()
    private val reasons = mutableMapOf<Reason, Int>()
    private val analyzers = mutableListOf<String>()

    fun add(sourceSet: String, printed: String) {
        for (match in printed.split("\n").mapNotNull { LINE.matchEntire(it) }) {
            val (analyzer, outcome, note) = match.destructured
            if (analyzer !in analyzers) {
                analyzers += analyzer
            }
            outcomes.count(Triple(sourceSet, analyzer, outcome))
            if (outcome != "OK" && note.isNotEmpty()) {
                reasons.count(Reason(sourceSet, analyzer, outcome, note.replace(NUMBER, "N").take(REASON_SHOWN)))
            }
        }
    }

    fun report(sets: List<String>): List<String> {
        val rows =
            sets.flatMap { sourceSet ->
                analyzers.mapNotNull { analyzer ->
                    val counts = OUTCOMES.map { outcomes[Triple(sourceSet, analyzer, it)] ?: 0 }
                    (listOf(sourceSet, analyzer) + counts).takeIf { counts.sum() > 0 }
                }
            }
        val why =
            reasons.entries
                .sortedWith(compareBy({ it.key.sourceSet }, { it.key.analyzer }, { -it.value }))
                .map { (reason, count) -> "${reason.sourceSet} ${reason.analyzer} ${reason.outcome} x$count: ${reason.text}" }
        return tableLines(listOf("Source set", "Analyzer") + OUTCOMES, rows) + "" + why
    }
}

private data class Reason(
    val sourceSet: String,
    val analyzer: String,
    val outcome: String,
    val text: String,
)

internal fun bySourceSet(tracked: List<String>, excluded: List<String>): Map<String, List<String>> =
    tracked
        .filter { path -> excluded.none { path.startsWith(it) } }
        .mapNotNull { path -> SOURCE_SET.find(path)?.let { it.groupValues[1] to path } }
        .groupBy({ it.first }, { it.second })

private val OUTCOMES = listOf("OK", "DEGRADED", "SKIPPED", "FAILED")
private val LINE = Regex("  (\\S+) +(${OUTCOMES.joinToString("|")}) +(?:cached|[\\d.]+ ms) *(.*)")
private val SOURCE_SET = Regex("/src/([^/]+)/")
private val NUMBER = Regex("\\d+")
private const val REASON_SHOWN = 110
