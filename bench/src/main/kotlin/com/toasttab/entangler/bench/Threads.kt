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
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.tableLines
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

internal class Threads(
    private val client: Client
) : CliktCommand(name = "threads") {
    private val seconds by option(help = "How long to sample").int().default(5)
    private val keep by option(help = "A file to keep the sample in").path()

    override fun help(context: Context): String =
        """
        Where the running worker's processor time goes, by kind of thread, from a macOS `sample` of its native stacks.

        Run it during a steady stage of a load benchmark. Sampling slows the worker while it runs, so read the shares, not the
        rates. Prints cores in use per kind of thread, then where the virtual threads' carriers were: compiled Java code, the JVM
        itself, or a system call, with the native callers of the most common system calls. Analyses and hook handlers all run on
        virtual threads.
        """.trimIndent()

    override fun run() {
        val kept = keep
        if (kept != null) {
            report(kept)
            return
        }
        @Suppress("ForbiddenMethodCall/systemTemp")
        val directory = Files.createTempDirectory("sample")
        try {
            report(directory.resolve("sample.txt"))
        } finally {
            deleteTree(directory)
        }
    }

    private fun report(target: Path) {
        client.run(listOf("sample", client.pid(), seconds.toString(), "1", "-file", target.toString()))
        threadsReport(target.readText().split("\n")).forEach { echo(it) }
    }
}

private class Sampled(
    val name: String,
    val total: Int,
) {
    val rows = mutableListOf<Row>()
}

private class Row(
    val depth: Int,
    val count: Int,
    val symbol: String,
    val library: String,
)

internal fun threadsReport(lines: List<String>): List<String> {
    val threads = sampled(lines)
    val running = linkedMapOf<String, Int>()
    val where = linkedMapOf<String, Int>()
    val callers = linkedMapOf<String, MutableMap<String, Int>>()
    for (thread in threads) {
        val label = KINDS.firstOrNull { it.second.containsMatchIn(thread.name) }?.first ?: "other"
        val path = mutableListOf<Row>()
        thread.rows.forEachIndexed { index, row ->
            while (path.isNotEmpty() && path.last().depth >= row.depth) {
                path.removeLast()
            }
            path += row
            val below = thread.rows.drop(index + 1).takeWhile { it.depth > row.depth }
            val own = row.count - below.filter { it.depth == below.first().depth }.sumOf { it.count }
            if (own > 0 && WAITING.none { row.symbol.startsWith(it) }) {
                running.count(label, own)
                if (label == VIRTUAL) {
                    when {
                        row.library == KERNEL -> {
                            where.count("system call ${row.symbol}", own)
                            val caller = path.dropLast(1).map { it.symbol }.filterNot { it.startsWith(UNNAMED) }.joinToString(" > ")
                            callers.getOrPut(row.symbol) { linkedMapOf() }.count(caller.takeLast(CALLER_SHOWN), own)
                        }

                        row.symbol.startsWith(UNNAMED) -> where.count("compiled Java code", own)

                        else -> where.count(row.library.ifEmpty { "unknown" }, own)
                    }
                }
            }
        }
    }
    val each = threads.maxOf { it.total }.toDouble()
    val virtual = (running[VIRTUAL] ?: 0).toDouble()
    val cores = running.mostCommon().map { (label, count) -> listOf(label, (count / each).fixed(2)) }
    val places = where.mostCommon(PLACES_SHOWN).map { (label, count) -> listOf(label, "${(PERCENT * count / virtual).fixed(1)}%") }
    return tableLines(listOf("Threads", "Cores in use"), cores + listOf(listOf("all", (running.values.sum() / each).fixed(2)))) +
        "" +
        tableLines(listOf("Virtual threads were in", "Share"), places) +
        "" +
        callers.entries.sortedByDescending { it.value.values.sum() }.take(CALLS_SHOWN).flatMap { (symbol, paths) ->
            paths.mostCommon(CALLERS_SHOWN).map { (path, count) -> "$symbol, ${(PERCENT * count / virtual).fixed(1)}%: $path" }
        }
}

private fun sampled(lines: List<String>): List<Sampled> {
    val begin = lines.indexOfFirst { it.startsWith("Call graph:") }
    val end = lines.indexOfFirst { it.startsWith("Total number in stack") }
    require(begin >= 0 && end >= 0) { "the listing has no call graph" }
    val threads = mutableListOf<Sampled>()
    for (line in lines.subList(begin + 1, end)) {
        val header = HEADER.matchEntire(line)
        val frame = FRAME.matchEntire(line)
        if (header != null) {
            threads += Sampled(header.groupValues[2].trim(), header.groupValues[1].toInt())
        } else if (frame != null && threads.isNotEmpty()) {
            val (indent, count, symbol, library) = frame.destructured
            threads.last().rows += Row(indent.length, count.toInt(), symbol.trim(), library)
        }
    }
    return threads
}

private const val VIRTUAL = "virtual threads"
private const val KERNEL = "libsystem_kernel.dylib"
private const val UNNAMED = "???"
private const val CALLER_SHOWN = 110
private const val PLACES_SHOWN = 12
private const val CALLS_SHOWN = 5
private const val CALLERS_SHOWN = 2
private val HEADER = Regex("^\\s+(\\d+) Thread_\\w+(?::?\\s*(.*))?$")
private val FRAME = Regex("^([\\s+!:|]+)(\\d+) (.+?)(?: {2}\\(in ([^)]+)\\))?(?: \\+ .*| \\[0x.*)?$")
private val WAITING =
    listOf(
        "__psynch_cvwait",
        "semaphore_wait_trap",
        "mach_msg2_trap",
        "mach_msg_overwrite",
        "__ulock_wait",
        "kevent",
        "__workq_kernreturn",
        "__accept",
        "__psynch_mutexwait",
        "__semwait_signal",
        "__select",
        "__sigwait",
        "poll",
    )
private val KINDS =
    listOf(
        VIRTUAL to Regex("ForkJoinPool-\\d+-worker"),
        "GC pauses" to Regex("GC Thread"),
        "GC concurrent marking" to Regex("G1 (Main Marker|Conc)"),
        "GC refinement and service" to Regex("G1 (Refine|Service)"),
        "JIT compiler" to Regex("Compiler"),
        "common fork-join pool" to Regex("ForkJoinPool"),
        "transport" to Regex("(front|unix-|HTTP-|http|accept|Dispatcher)"),
    )
