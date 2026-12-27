package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.table
import kotlinx.serialization.json.JsonObject
import kotlin.io.path.exists

internal class Report(
    private val places: Places
) : CliktCommand(name = "report") {
    private val results by argument(help = "The results file, by default evals/var/results.jsonl").path().optional()

    override fun help(context: Context): String =
        "Prints the sessions the run command recorded as a table, what entangler changed for each task and model, and the quality grades."

    override fun run() {
        val file = results ?: places.results
        if (!file.exists()) {
            throw refusal("no results at $file")
        }
        val rows = ran(records(file))
        val quality = qualityReport(rows, records(file.resolveSibling(QUALITY))) { "${it.need("harness")}, ${it.need("model")}" }
        echo(report(rows) + quality, trailingNewline = false)
    }
}

internal fun report(rows: List<JsonObject>): String {
    val cells = rows.groupBy { Cell(LEVELS.getValue(it.need("level")), it.need("task"), it.need("harness"), it.need("model"), it.need("arm")) }
    val sorted = cells.toSortedMap(compareBy<Cell>({ it.rank }, { it.task }, { it.harness }, { it.model }, { it.arm }))
    val each =
        sorted.map { (cell, group) ->
            listOf(
                group.first().need("level"),
                cell.task,
                "${cell.harness}, ${cell.model}",
                cell.arm,
                middle(group, "seconds").fixed(0) + " s",
                dollars(cost(group)),
                middle(group, "gradle_runs").fixed(0),
                middle(group, "gradle_seconds").fixed(0) + " s",
                "${group.count { it.has("check_passes") }} of ${group.size}",
                "${group.count { it.has("accepted") }} of ${group.size}",
                middle(group, "tests_added").fixed(0),
                group.size,
            )
        }
    val changed =
        sorted.filterKeys { it.arm == "on" }.mapNotNull { (cell, group) ->
            cells[cell.copy(arm = "off")]?.let { other ->
                val inside = { key: String -> median(group.filter { it.has("entangler") }.mapNotNull { it.child("entangler").number(key) }) }
                listOf(
                    cell.task,
                    "${cell.harness}, ${cell.model}",
                    "${middle(group, "seconds").fixed(0)} / ${middle(other, "seconds").fixed(0)} s",
                    "${dollars(cost(group))} / ${dollars(cost(other))}",
                    "${middle(group, "gradle_seconds").fixed(0)} / ${middle(other, "gradle_seconds").fixed(0)} s",
                    inside("hook_seconds").fixed(1) + " s",
                    "${inside("analyses").fixed(0)} (${inside("analyses_cached").fixed(0)})",
                    inside("findings_told").fixed(0),
                    inside("stops_held").fixed(0),
                )
            }
        }
    val levels =
        cells
            .entries
            .groupBy({ (cell, group) -> Triple(cell.rank, group.first().need("level"), cell.arm) }, { it.value })
            .toSortedMap(compareBy<Triple<Int, String, String>>({ it.first }, { it.second }, { it.third }))
            .map { (level, groups) ->
                val every = groups.flatten()
                listOf(
                    level.second,
                    level.third,
                    groups.sumOf { middle(it, "seconds") }.fixed(0) + " s",
                    dollars(groups.mapNotNull { cost(it) }.sum()),
                    groups.sumOf { middle(it, "gradle_seconds") }.fixed(0) + " s",
                    "${every.count { it.has("check_passes") }} of ${every.size}",
                    "${every.count { it.has("accepted") }} of ${every.size}",
                )
            }
    return table(EACH, each) +
        "What entangler did in the sessions it ran in, and the same task and model without it:\n\n" +
        table(CHANGED, changed) +
        "By level, summed over one median session per task and model:\n\n" +
        table(BY_LEVEL, levels) +
        "${rows.size} sessions, ${dollars(spent(rows))} in all where the cost is known.\n"
}

private data class Cell(
    val rank: Int,
    val task: String,
    val harness: String,
    val model: String,
    val arm: String,
)

private fun middle(group: List<JsonObject>, key: String): Double =
    median(group.map { it.number(key) ?: error("no number \"$key\" in the row of ${it["run"]}") })

private fun cost(group: List<JsonObject>): Double? =
    group.map { it.number("cost_usd") }.takeIf { null !in it }?.let { median(it.filterNotNull()) }

private val LEVELS = mapOf("easy" to 0, "medium" to 1, "heavy" to 2)
private val EACH =
    listOf("Level", "Task", "Model", "Entangler", "Runtime", "Cost", "Gradle runs", "In Gradle", "`check` passes", "Hidden test passes") +
        listOf("Tests added", "Sessions")
private val CHANGED =
    listOf("Task", "Model", "Runtime with / without", "Cost with / without", "In Gradle with / without", "In entangler's hooks") +
        listOf("Analyses (from memory)", "Findings told", "Turns held")
private val BY_LEVEL = listOf("Level", "Entangler", "Runtime", "Cost", "In Gradle", "`check` passes", "Hidden test passes")
