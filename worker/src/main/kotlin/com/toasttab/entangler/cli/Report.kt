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

package com.toasttab.entangler.cli

import com.toasttab.entangler.MICROS_PER_MILLI
import com.toasttab.entangler.analyzer.api.bool
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.long
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.parseObject
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.useLines

internal object Report {
    fun render(log: Path): String {
        if (!log.exists()) {
            return "no events recorded yet\n"
        }
        val events = log.useLines { lines -> lines.mapNotNull(::parseObject).toList() }
        val told = events.flatMap { it.list("told") }.filterIsInstance<JsonObject>()
        val analyses = events.flatMap { it.list("analyses") }.filterIsInstance<JsonObject>()
        val stops = events.filter { it.str("event") == "Stop" }
        val asking = events.filter { it.obj("tasks")?.str("verdict") != null }
        val sessions = events.mapNotNull { it.str("session") }.distinct().size
        return buildString {
            append("events ${events.size}, sessions $sessions\n")
            append("\nhook time by event (ms)\n")
            events.groupBy { "${it.str("harness")} ${it.str("event")}" }.toSortedMap().forEach { (name, group) ->
                val millis = group.map { (it.int("micros") ?: 0) / MICROS_PER_MILLI }.sorted()
                append(
                    "  %-28s n=%-5d p50=%-8.1f p90=%-8.1f max=%.1f\n".format(
                        name,
                        group.size,
                        percentile(millis, 0.5),
                        percentile(millis, 0.9),
                        millis.last()
                    )
                )
            }
            append("\nanalyzer runs (ms)\n")
            analyses.groupBy { it.str("analyzer").orEmpty() }.toSortedMap().forEach { (name, group) ->
                val fresh = group.filterNot { it.bool("cached") }.map { (it.int("micros") ?: 0) / MICROS_PER_MILLI }.sorted()
                val outcomes = group.groupingBy { it.str("outcome").orEmpty() }.eachCount().toSortedMap()
                append(
                    "  %-11s n=%-5d cached=%-5d p50=%-7.1f p90=%-7.1f %s\n".format(
                        name,
                        group.size,
                        group.size - fresh.size,
                        percentile(fresh, 0.5),
                        percentile(fresh, 0.9),
                        outcomes
                    )
                )
            }
            val failed =
                events.flatMap { event ->
                    event.list("analyses").filterIsInstance<JsonObject>().filter { it.str("outcome") == "FAILED" }.map { event to it }
                }
            append("\nanalyses that failed: ${failed.size}\n")
            failed.groupBy { (_, analysis) -> "${analysis.str("analyzer")}: ${analysis.str("note").orEmpty().lineSequence().first().take(200)}" }
                .entries.sortedByDescending { it.value.size }.take(20).forEach { (what, group) ->
                    val (event, analysis) = group.last()
                    val time = Instant.ofEpochMilli(event.long("at") ?: 0).toString().take(16)
                    append("  %4d %s, last %s in %s\n".format(group.size, what, time, analysis.str("file")))
                }
            append("\nfindings told to the agent: ${told.size}, withheld as unreliable: ${events.sumOf { it.int("withheld") ?: 0 }}\n")
            told.groupingBy {
                "${it.str("analyzer")} ${it.str("rule")}"
            }.eachCount().entries.sortedByDescending { it.value }.take(20).forEach { append("  %4d %s\n".format(it.value, it.key)) }
            append(
                "\nGradle asked for tasks the analyzers repeat: ${asking.size} times, in ${asking.mapNotNull {
                    it.str("session")
                }.distinct().size} of $sessions sessions\n"
            )
            asking.mapNotNull { it.obj("tasks") }.groupingBy { "${it.str("verdict")}: ${it.str("asked")}" }.eachCount().entries
                .sortedByDescending { it.value }.take(20).forEach { append("  %4d %s\n".format(it.value, it.key)) }
            append("\nturn ends ${stops.size}, blocked ${stops.count { it.bool("blocked") }}, ")
            append(
                "findings fixed before the turn ended ${stops.sumOf {
                    it.int("resolved") ?: 0
                }}, still present ${stops.sumOf { it.int("unresolved") ?: 0 }}\n"
            )
        }
    }

    private fun percentile(sorted: List<Double>, fraction: Double): Double =
        if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * fraction).toInt()]
}
