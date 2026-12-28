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
import com.github.ajalt.clikt.parameters.types.int
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.tableLines

internal class Locks(
    private val input: () -> Sequence<String>
) : CliktCommand(name = "locks") {
    private val thread by argument(help = "A regex the whole name of a thread has to match")
    private val rows by argument(help = "Waiting places to list, 25 by default").int().default(25)

    override fun help(context: Context): String =
        """
        Time threads spent blocked, from a JFR recording of contended monitor enters and parks.

        Reads what `jfr print --events jdk.JavaMonitorEnter,jdk.ThreadPark --stack-depth 48 <file>` prints, which
        `bench/profile.sh locks` runs. A contended monitor enter is a thread waiting for a `synchronized` block that another
        thread is in. A park is a thread waiting inside java.util.concurrent: for a lock, for a result, or for work. Each event is
        attributed to its innermost frame that is not the JDK's, so the report says whose code was waiting. Parks with no such
        frame are threads waiting for work and are reported as idle.
        """.trimIndent()

    override fun run() =
        locksReport(events(input(), WAITS.keys), Regex(thread), rows).forEach { echo(it) }
}

internal data class Waits(
    val count: Int = 0,
    val millis: Double = 0.0,
    val longest: Double = 0.0,
) {
    fun and(duration: Double): Waits =
        Waits(count + 1, millis + duration, maxOf(longest, duration))
}

private data class Site(
    val kind: String,
    val waitedOn: String,
    val frame: String,
)

internal fun millis(text: String): Double =
    DURATION.findAll(text).sumOf { it.groupValues[1].replace(",", "").toDouble() * UNITS.getValue(it.groupValues[2]) }

internal fun locksReport(events: Sequence<JfrEvent>, thread: Regex, rows: Int): List<String> {
    val bySite = linkedMapOf<Site, Waits>()
    val byKind = mutableMapOf<String, Waits>()
    var idle = Waits()
    for (event in events) {
        val name = threadName(event.fields["eventThread"])
        val length = event.fields["duration"]
        if (length != null && name != null && thread.matches(name)) {
            val kind = WAITS.getValue(event.kind)
            val duration = millis(length)
            val waitedOn = WAITED_ON.firstNotNullOfOrNull { event.fields[it]?.trim()?.ifEmpty { null } }?.split(WHITESPACE)?.first() ?: "?"
            val frame = event.frames.firstOrNull { frame -> JDK.none { frame.startsWith(it) } }
            if (kind == PARK && frame == null) {
                idle = idle.and(duration)
            } else {
                val site = Site(kind, waitedOn, frame ?: "?")
                bySite[site] = (bySite[site] ?: Waits()).and(duration)
                byKind[kind] = (byKind[kind] ?: Waits()).and(duration)
            }
        }
    }
    val kinds = WAITS.values.map { listOf("$it, all") + cells(byKind[it] ?: Waits()) }
    val sites = bySite.entries.sortedByDescending { it.value.millis }.take(rows)
    val idling = listOf("park with no frame outside the JDK (waiting for work)") + cells(idle)
    return tableLines(listOf("Waiting in", "Waits", "Total ms", "Longest ms"), kinds + listOf(idling)) + "" +
        tableLines(
            listOf("Kind", "Waited on", "Innermost frame outside the JDK", "Waits", "Total ms", "Longest ms"),
            sites.map { (site, waits) -> listOf(site.kind, site.waitedOn, site.frame) + cells(waits) },
        )
}

private fun cells(waits: Waits): List<Any> =
    listOf(waits.count, waits.millis.fixed(1), waits.longest.fixed(2))

private const val PARK = "park"
private val WAITS = linkedMapOf("jdk.JavaMonitorEnter" to "monitor", "jdk.ThreadPark" to PARK)
private val JDK = listOf("java.", "jdk.", "sun.", "javax.")
private val DURATION = Regex("([\\d.,]+) (ms|s|m|h|d)\\b")
private val UNITS = mapOf("ms" to 1.0, "s" to 1_000.0, "m" to 60_000.0, "h" to 3_600_000.0, "d" to 86_400_000.0)
private val WAITED_ON = listOf("monitorClass", "parkedClass")
private val WHITESPACE = Regex("\\s+")
