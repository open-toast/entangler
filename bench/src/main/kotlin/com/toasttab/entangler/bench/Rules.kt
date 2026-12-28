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
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.tableLines

internal class Rules(
    private val client: Client,
    private val aloneSeconds: Double,
) : CliktCommand(name = "rules") {
    private val worktree by argument(help = "The worktree the files are in").path()
    private val files by filesOption()
    private val sessions by option(help = "Sessions checking at once").int().default(10)
    private val seconds by option(help = "How long they check").double().default(30.0)
    private val warmSeconds by option(help = "How long the warm-up runs").double().default(15.0)
    private val rows by option(help = "Rules to list for each analyzer").int().default(20)
    private val name by option(help = "The name of the recording in the worker's scratch directory").default("rules")

    override fun help(context: Context): String =
        """
        What each rule costs: profiles the worker while sessions check files, then splits every analyzer's time among its rules.

        Session i checks file i of the list back to back, as in load, so more sessions cover more files. The profile samples
        stacks every millisecond. A sample belongs to the rule whose class is the first rule frame below the analyzer's entry
        point, so a rule is charged for everything it calls, including type resolution it is the first to ask for. Shares are
        exact for the files checked. Milliseconds per check are the share of the analyzer's median time inside the analyzer,
        which is an estimate.
        """.trimIndent()

    override fun run() {
        val load = Sessions(client, client.sources(files, worktree))
        profile("start")
        load.prepare(sessions, warmSeconds, aloneSeconds)
        val stage = load.stage(List(sessions) { it }, seconds(seconds), 0.0)
        profile("stop")
        val cells = loadCells(sessions, stage, emptyMap(), emptyMap(), emptyList())
        val samples = stacks(profile("samples").lineSequence(), ANALYSIS_THREADS).toList()
        echo(
            "$sessions sessions, ${seconds.fixed(
                0
            )} s, ${cells[1]} checks/s, wall p50 / p90 / p99 ${cells[2]} ms, ${samples.size} samples on analysis threads\n"
        )
        for (analyzer in PROFILED.filter { it.name in load.analyzers }) {
            val counts = attribute(samples.asSequence(), analyzer.root, analyzer.owners, analyzer.without)
            rulesSection(analyzer.name, median(stage.inside[analyzer.name].orEmpty()), counts, rows).forEach { echo(it) }
        }
    }

    private fun profile(action: String): String {
        val command = listOf(client.installation.home.resolve("bench/profile.sh").toString(), action, name)
        return client.run(command).orFail(command)
    }
}

internal class Profiled(
    val name: String,
    val root: Regex,
    val owners: List<Regex>,
    val without: Regex? = null,
)

internal fun rulesSection(analyzer: String, inside: Double, counts: Map<String, Int>, rows: Int): List<String> {
    val total = counts.values.sum()
    if (total == 0) {
        return emptyList()
    }

    fun row(label: String, count: Int): List<String> =
        listOf(label, "${(PERCENT * count / total).fixed(1)}%", (inside * count / total).fixed(2))

    val rest = counts.mostCommon().drop(rows).sumOf { it.second }
    val listed =
        counts.mostCommon(rows).map { (name, count) -> row(LABELS[name] ?: name, count) } +
            listOfNotNull(row("(${counts.size - rows} more)", rest).takeIf { rest > 0 })
    return listOf("### $analyzer: ${inside.fixed(0)} ms per check, $total samples\n") +
        tableLines(listOf("Rule", "Share", "ms per check"), listed) +
        ""
}

internal val PROFILED =
    listOf(
        Profiled(
            "lint",
            Regex("LintTool\\.analyze"),
            listOf(Regex("[a-z]Detector(\\$|$)"), Regex("AnnotationHandler"), Regex("\\.lint\\.(checks|translation)\\.")),
        ),
        Profiled("detekt-tr", Regex("DetektTool\\.typed"), listOf(Regex("\\.rules\\."), Regex("KaDiagnosticProvider"))),
        Profiled("detekt", Regex("DetektTool\\.analyze"), listOf(Regex("\\.rules\\.")), Regex("DetektTool\\.typed")),
        Profiled("spotless", Regex("SpotlessTool\\.analyze"), listOf(Regex("[a-z]Rule(Wrapper)?(\\$|$)"))),
    )

private val LABELS =
    mapOf(
        NO_OWNER to "(the analyzer itself)",
        "KaDiagnosticProviderKt" to "(compiler diagnostics, for the compile check)",
        "AnnotationHandler" to "(annotation checks)",
    )
private val ANALYSIS_THREADS = Regex("analysis-.*")
