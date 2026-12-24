package com.toasttab.entangler.cli

import com.toasttab.entangler.bool
import com.toasttab.entangler.int
import com.toasttab.entangler.list
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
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
        val tasks = events.mapNotNull { it.obj("tasks") }
        return buildString {
            append("events ${events.size}, sessions ${events.mapNotNull { it.str("session") }.distinct().size}\n")
            append("\nhook time by event (ms)\n")
            events.groupBy { "${it.str("harness")} ${it.str("event")}" }.toSortedMap().forEach { (name, group) ->
                val millis = group.map { (it.int("micros") ?: 0) / 1000.0 }.sorted()
                append("  %-28s n=%-5d p50=%-8.1f p90=%-8.1f max=%.1f\n".format(name, group.size, percentile(millis, 0.5), percentile(millis, 0.9), millis.last()))
            }
            append("\nanalyzer runs (ms)\n")
            analyses.groupBy { it.str("analyzer").orEmpty() }.toSortedMap().forEach { (name, group) ->
                val fresh = group.filterNot { it.bool("cached") }.map { (it.int("micros") ?: 0) / 1000.0 }.sorted()
                val outcomes = group.groupingBy { it.str("outcome").orEmpty() }.eachCount().toSortedMap()
                append("  %-11s n=%-5d cached=%-5d p50=%-7.1f p90=%-7.1f %s\n".format(name, group.size, group.size - fresh.size, percentile(fresh, 0.5), percentile(fresh, 0.9), outcomes))
            }
            append("\nfindings told to the agent: ${told.size}, withheld for compile errors: ${events.sumOf { it.int("withheld") ?: 0 }}\n")
            told.groupingBy { "${it.str("analyzer")} ${it.str("rule")}" }.eachCount().entries.sortedByDescending { it.value }.take(20).forEach { append("  %4d %s\n".format(it.value, it.key)) }
            append("\nGradle tasks answered in place of running: ${tasks.count { it.bool("answered") }}, let run: ${tasks.count { !it.bool("answered") }}\n")
            tasks.groupingBy { "${it.str("how") ?: if (it.bool("answered")) "answered" else "let run, ${it.str("why")}"}: ${it.str("asked")}" }.eachCount().entries
                .sortedByDescending { it.value }.take(20).forEach { append("  %4d %s\n".format(it.value, it.key)) }
            append("\nturn ends ${stops.size}, blocked ${stops.count { it.bool("blocked") }}, ")
            append("findings fixed before the turn ended ${stops.sumOf { it.int("resolved") ?: 0 }}, still present ${stops.sumOf { it.int("unresolved") ?: 0 }}\n")
        }
    }

    private fun percentile(sorted: List<Double>, fraction: Double): Double =
        if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * fraction).toInt()]
}
