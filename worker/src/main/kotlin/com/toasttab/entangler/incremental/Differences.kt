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

package com.toasttab.entangler.incremental

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

internal class Differences(
    val content: Map<String, List<String>>,
    val order: Map<String, List<String>>
) {
    val none: Boolean = content.isEmpty() && order.isEmpty()
}

internal fun differences(tooling: Map<String, String>, task: Map<String, String>): Differences? {
    val content = sortedMapOf<String, List<String>>()
    val order = sortedMapOf<String, List<String>>()
    for (file in (tooling.keys + task.keys).toSortedSet()) {
        val one = tooling[file]?.let(::facts)
        val other = task[file]?.let(::facts)
        if (one == null || other == null) {
            content[named(file)] = listOf(if (one == null) MISSING_TOOLING else MISSING_TASK)
            continue
        }
        val facts = (one.keys + other.keys).filter { one[it] != other[it] }.sorted()
        if (facts.any { it in SCRIPT_FACTS }) {
            return null
        }
        val (reordered, changed) = facts.partition { unordered(one[it]) == unordered(other[it]) }
        if (changed.isNotEmpty()) {
            content[named(file)] = changed
        }
        if (reordered.isNotEmpty()) {
            order[named(file)] = reordered
        }
    }
    return Differences(content, order)
}

private fun unordered(text: String?): String? =
    text?.let { runCatching { unordered(READING.decodeFromString<JsonElement>(it)) }.getOrDefault(it) }

private fun unordered(element: JsonElement): String =
    runCatching { READING.decodeFromJsonElement<Map<String, JsonElement>>(element) }
        .map { held -> held.toSortedMap().map { (name, value) -> "$name=${unordered(value)}" }.toString() }
        .recoverCatching { READING.decodeFromJsonElement<List<JsonElement>>(element).map(::unordered).sorted().toString() }
        .getOrDefault(element.toString())

private fun facts(text: String): Map<String, String> =
    runCatching { READING.decodeFromString<Map<String, JsonElement>>(text) }
        .getOrNull()
        ?.mapValues { (name, value) -> (if (name == SECTIONS) sections(value) else value.toString()).replace(DISTRIBUTION, UNPACKED) }
        ?: mapOf(UNREADABLE to text)

private fun sections(sections: JsonElement): String =
    runCatching { READING.decodeFromJsonElement<Map<String, JsonElement>>(sections) }
        .getOrNull()
        ?.toSortedMap()
        ?.map { (id, section) -> "$id=${if (id == LINT) lint(section) else section.toString()}" }
        ?.joinToString(";")
        ?: sections.toString()

private fun lint(section: JsonElement): String =
    runCatching { READING.decodeFromJsonElement<Map<String, JsonElement>>(section) }
        .getOrNull()
        ?.toSortedMap()
        ?.map { (name, value) -> "$name=${if (name == VARIANTS) variants(value) else value.toString()}" }
        ?.joinToString(";")
        ?: section.toString()

private fun variants(variants: JsonElement): String =
    runCatching { READING.decodeFromJsonElement<Map<String, List<JsonElement>>>(variants) }
        .getOrNull()
        ?.toSortedMap()
        ?.map { (name, listed) -> "$name=${listed.map { it.toString() }.sorted()}" }
        ?.joinToString(";")
        ?: variants.toString()

private fun named(file: String): String =
    if ('/' in file) file.removeSuffix(REPORT) else file.removeSuffix(REPORT).replace('%', ':')

private val READING = Json
private const val REPORT = ".json"
private const val SECTIONS = "sections"
private const val LINT = "lint"
private const val VARIANTS = "variants"
private const val UNREADABLE = "unreadable"
private const val MISSING_TOOLING = "not reported through the Tooling API"
private const val MISSING_TASK = "not reported by the task"

private val SCRIPT_FACTS = setOf("script", "read")

private val DISTRIBUTION = Regex("""-(bin|all)/[0-9a-z]+/""")
private const val UNPACKED = "-dist/unpacked/"
