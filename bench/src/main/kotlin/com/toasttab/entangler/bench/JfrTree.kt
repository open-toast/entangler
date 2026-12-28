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
import com.github.ajalt.clikt.parameters.arguments.default
import com.toasttab.entangler.client.fixed

internal class JfrTree(
    private val input: () -> Sequence<String>
) : CliktCommand(name = "jfr-tree") {
    private val thread by argument(help = "A regex the whole name of a thread has to match, or - to count samples per thread")
    private val minPercent by argument(help = "The smallest share of the samples to show, 2 by default").default("")
    private val root by argument(help = "A regex of the frame to start the tree at").default("")
    private val maxDepth by argument(help = "The deepest level to show, 60 by default").default("")
    private val cut by argument(help = "A regex of the classes to cut stacks at, or to leave stacks out by after a !").default("")

    override fun help(context: Context): String =
        """
        Call tree of JFR samples, Java and native, for the threads whose whole name matches a regex.

        Reads the samples that `bench/profile.sh samples <name>` prints. With "-" as the thread regex, lists sample counts per
        thread instead. Analyzers share the analysis-N threads, so pick one analyzer with the root frame regex, for example:

        jfr-tree 'analysis-.*' 2 'LintTool.analyze'

        A stack is cut at the first frame below the root whose class matches the cut regex, and everything from there on counts as
        "(cut)". With "!" before the regex, such stacks are left out instead, which leaves the tree of the analyzer's own time
        when the regex names the rule classes. An empty argument stands for its default.
        """.trimIndent()

    override fun run() {
        val samples = events(input(), SAMPLES).filter { it.frames.isNotEmpty() && threadName(it.fields["sampledThread"]) != null }
        val lines =
            if (thread == "-") {
                threadCounts(samples)
            } else {
                callTree(
                    samples,
                    thread,
                    minPercent.toDoubleOrNull() ?: MIN_PERCENT,
                    root.ifEmpty { null },
                    maxDepth.toIntOrNull() ?: MAX_DEPTH,
                    cut.ifEmpty { null },
                )
            }
        lines.forEach { echo(it) }
    }
}

internal fun threadCounts(samples: Sequence<JfrEvent>): List<String> {
    val all = mutableMapOf<String, Int>()
    val native = mutableMapOf<String, Int>()
    for (sample in samples) {
        val name = threadName(sample.fields["sampledThread"]).orEmpty()
        all.count(name)
        native.count(name, if (sample.kind == NATIVE_SAMPLE) 1 else 0)
    }
    return all.mostCommon(THREADS_SHOWN).map { (name, count) ->
        "${count.toString().padStart(COUNT_WIDTH)}  ${name.padEnd(THREAD_WIDTH)} ${native.getValue(name)} in native code"
    }
}

internal fun callTree(
    samples: Sequence<JfrEvent>,
    thread: String,
    minPercent: Double,
    root: String?,
    maxDepth: Int,
    cut: String?
): List<String> {
    val pattern = Regex(thread)
    val selected = samples.filter { pattern.matches(threadName(it.fields["sampledThread"]).orEmpty()) }.toList()
    val native = selected.count { it.kind == NATIVE_SAMPLE }
    val lines = mutableListOf<String>()
    var stacks = selected.map { it.frames.reversed() }
    if (root == null) {
        lines += "samples on $thread: ${stacks.size} ($native in native code)"
    } else {
        val from = Regex(root)
        val trimmed = stacks.mapNotNull { stack -> stack.indexOfFirst { from.containsMatchIn(it) }.takeIf { it >= 0 }?.let { stack.drop(it) } }
        lines += "samples on $thread: ${stacks.size} ($native in native code), under $root: ${trimmed.size}"
        stacks = trimmed
    }
    if (cut != null) {
        val classes = Regex(cut.trimStart('!'))
        val kept =
            stacks.mapNotNull { stack ->
                val index = stack.drop(1).indexOfFirst { classes.containsMatchIn(classOf(it)) }
                when {
                    index < 0 -> stack
                    cut.startsWith("!") -> null
                    else -> stack.take(index + 1) + "(cut)"
                }
            }
        if (cut.startsWith("!")) {
            lines += "left out ${stacks.size - kept.size} of ${stacks.size} samples with a frame matching ${classes.pattern}"
        }
        stacks = kept
    }
    val total = stacks.size.coerceAtLeast(1)
    val tree = Node()
    for (stack in stacks) {
        var node = tree
        for (frame in stack) {
            node = node.children.getOrPut(frame) { Node() }
            node.count++
        }
    }
    show(tree, 0, total, minPercent, maxDepth, lines)
    val leaves = mutableMapOf<String, Int>()
    stacks.forEach { leaves.count(it.last()) }
    return lines + "--- top self frames" + leaves.mostCommon(LEAVES_SHOWN).map { (frame, count) -> "${share(count, total)}  $frame" }
}

private class Node {
    var count = 0
    val children = linkedMapOf<String, Node>()
}

private fun show(node: Node, depth: Int, total: Int, minPercent: Double, maxDepth: Int, lines: MutableList<String>) {
    if (depth > maxDepth) {
        return
    }
    for ((frame, child) in node.children.entries.sortedByDescending { it.value.count }) {
        if (PERCENT * child.count / total >= minPercent) {
            val chain = mutableListOf(frame)
            var tip = child
            while (tip.children.size == 1 && tip.children.values.first().count >= tip.count * CHAINED) {
                chain += tip.children.keys.first()
                tip = tip.children.values.first()
            }
            val label = if (chain.size == 1) short(frame) else "${short(frame)} ... ${short(chain.last())} (${chain.size} frames)"
            lines += "${"  ".repeat(depth)}${share(child.count, total)}  $label"
            show(tip, depth + 1, total, minPercent, maxDepth, lines)
        }
    }
}

internal fun share(count: Int, total: Int): String =
    "${(PERCENT * count / total).fixed(1).padStart(SHARE_WIDTH)}%"

internal fun short(frame: String): String =
    frame.split(".").takeLast(2).joinToString(".")

private const val SHARE_WIDTH = 5
private const val MIN_PERCENT = 2.0
private const val MAX_DEPTH = 60
private const val CHAINED = 0.97
private const val THREADS_SHOWN = 30
private const val LEAVES_SHOWN = 25
private const val COUNT_WIDTH = 7
private const val THREAD_WIDTH = 34
