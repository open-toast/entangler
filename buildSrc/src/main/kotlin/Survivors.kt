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

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

internal data class Change(
    val type: String,
    val method: String,
    val signature: String,
    val mutator: String,
    val effect: String
) : Comparable<Change> {
    override fun compareTo(other: Change): Int =
        ORDER.compare(this, other)
}

internal data class Mutant(
    val change: Change,
    val source: String,
    val line: Int,
    val caught: Boolean
)

internal data class Listed(
    val change: Change,
    val count: Int,
    val reason: String
)

internal class Compared(
    val unlisted: List<Mutant>,
    val open: List<Mutant>
)

internal fun mutants(xml: File): List<Mutant> {
    val changes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).getElementsByTagName("mutation")
    return (0 until changes.length).map { index ->
        val made = changes.item(index) as Element
        val said = { name: String -> made.getElementsByTagName(name).item(0)?.textContent.orEmpty() }
        Mutant(
            Change(
                said("mutatedClass"),
                said("mutatedMethod"),
                said("methodDescription"),
                said("mutator").substringAfterLast('.'),
                said("description")
            ),
            said("sourceFile"),
            said("lineNumber").toInt(),
            made.getAttribute("status") !in UNCAUGHT,
        )
    }
}

internal fun listed(text: String): List<Listed> =
    text.lines().filter { it.isNotBlank() }.map { line ->
        val fields = line.split('\t')
        val count = fields.getOrNull(COUNT)?.toIntOrNull()
        require(fields.size == FIELDS && count != null && judged(fields[REASON])) {
            "not a line of a list of survivors: $line"
        }
        Listed(Change(fields[0], fields[1], fields[2], fields[3], fields[4]), count, fields[REASON])
    }

internal fun written(entries: List<Listed>): String =
    entries.sortedBy { it.change }.joinToString("") { entry ->
        val change = entry.change
        listOf(change.type, change.method, change.signature, change.mutator, change.effect, entry.count, entry.reason).joinToString("\t") + "\n"
    }

internal fun compared(mutants: List<Mutant>, list: List<Listed>): Compared {
    val entries = list.associateBy { it.change }
    val survivors = mutants.filterNot { it.caught }.groupBy { it.change }
    val unlisted = survivors.filter { (change, found) -> found.size > (entries[change]?.count ?: 0) }
    val open = survivors.filter { (change, _) -> change !in unlisted && entries[change]?.reason == OPEN }
    return Compared(unlisted.values.flatten().sortedWith(PLACE), open.values.flatten().sortedWith(PLACE))
}

internal fun recorded(mutants: List<Mutant>, list: List<Listed>, every: Boolean): List<Listed> {
    val changed = mutants.mapTo(mutableSetOf()) { it.change.type }
    val reasons = list.associate { it.change to it.reason }
    val kept = if (every) emptyList() else list.filter { it.change.type !in changed }
    val found =
        mutants
            .filterNot { it.caught }
            .groupingBy { it.change }
            .eachCount()
            .map { (change, count) -> Listed(change, count, reasons[change] ?: OPEN) }
    return (kept + found).sortedBy { it.change }
}

internal fun Mutant.printed(): String =
    "  $source:$line ${change.type.substringAfterLast('.')}.${change.method} ${change.mutator.removeSuffix("Mutator")}: ${change.effect}"

private fun judged(reason: String): Boolean =
    reason == OPEN || JUDGEMENTS.any { reason.startsWith("$it: ") && reason.length > it.length + 2 }

internal const val OPEN = "open"

private val JUDGEMENTS = listOf("generated", "unobservable", "environment")
private val UNCAUGHT = setOf("SURVIVED", "NO_COVERAGE")
private const val COUNT = 5
private const val REASON = 6
private const val FIELDS = 7
private val ORDER = compareBy<Change>({ it.type }, { it.method }, { it.signature }, { it.mutator }, { it.effect })
private val PLACE = compareBy<Mutant>({ it.change.type }, { it.line }, { it.change })
