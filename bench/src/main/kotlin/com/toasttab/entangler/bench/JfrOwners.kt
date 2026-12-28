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

internal class JfrOwners(
    private val input: () -> Sequence<String>
) : CliktCommand(name = "jfr-owners") {
    private val thread by argument(help = "A regex the whole name of a thread has to match")
    private val root by argument(help = "A regex of the frame to count under")
    private val owners by argument(help = "Regexes of the classes that own time, the first to try first").multiple(required = true)
    private val without by option(help = "Leave out samples with a frame below the root that matches this regex")
    private val rows by option(help = "Owners to list").int().default(30)

    override fun help(context: Context): String =
        """
        Which code owns the time under one frame of a JFR profile.

        Reads the samples that `bench/profile.sh samples <name>` prints. A sample goes to the first frame below the root frame
        whose class matches the first owner regex. A sample with no such frame is tried against the next owner regex, and one that
        matches none goes to "(none)". For example, lint's detectors by cost:

        jfr-owners 'analysis-.*' 'LintTool.analyze' '\.lint\.checks\.' 'AnnotationHandler'
        """.trimIndent()

    override fun run() {
        val counts = attribute(stacks(input(), Regex(thread)), Regex(root), owners.map { Regex(it) }, without?.let { Regex(it) })
        ownersReport(root, counts, rows).forEach { echo(it) }
    }
}

internal fun owner(frames: List<String>, patterns: List<Regex>): String =
    patterns
        .firstNotNullOfOrNull { pattern -> frames.map { classOf(it) }.firstOrNull { pattern.containsMatchIn(it) } }
        ?.substringBefore("$")
        ?.substringAfterLast(".")
        ?: NO_OWNER

internal fun attribute(samples: Sequence<List<String>>, root: Regex, patterns: List<Regex>, without: Regex?): Map<String, Int> {
    val owners = mutableMapOf<String, Int>()
    for (stack in samples) {
        val index = stack.indexOfFirst { root.containsMatchIn(it) }
        val below = stack.drop(index + 1)
        if (index >= 0 && (without == null || below.none { without.containsMatchIn(it) })) {
            owners.count(owner(below, patterns))
        }
    }
    return owners
}

internal fun ownersReport(root: String, counts: Map<String, Int>, rows: Int): List<String> {
    val total = counts.values.sum()
    return listOf("samples under $root: $total") +
        counts.mostCommon(rows).map { (name, count) -> "${share(count, total)}  $name" }
}

internal const val NO_OWNER = "(none)"
internal const val PERCENT = 100.0
