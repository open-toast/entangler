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

package com.toasttab.entangler.regression

internal data class Finding(
    val rule: String,
    val line: Int,
    val column: Int,
) : Comparable<Finding> {
    override fun compareTo(other: Finding): Int =
        ORDER.compare(this, other)

    override fun toString(): String =
        "('$rule', $line, $column)"
}

internal data class Analysis(
    val line: String,
    val outcome: String,
    val findings: Set<Finding>,
) {
    fun reports(rule: String): Boolean =
        findings.any { it.rule == rule }
}

internal fun checked(output: String): Map<String, Map<String, Analysis>> {
    val files = mutableMapOf<String, MutableMap<String, Analysis>>()
    var file = ""
    var analyzer = ""
    for (line in output.lines()) {
        val words = line.trim().split(WHITESPACE)
        if (line.startsWith("    ")) {
            val finding = finding(words) ?: continue
            files[file]?.computeIfPresent(analyzer) { _, analysis -> analysis.copy(findings = analysis.findings + finding) }
        } else if (line.startsWith("  ")) {
            analyzer = words.first()
            files[file]?.set(analyzer, Analysis(line, words.getOrElse(1) { "" }, emptySet()))
        } else if (line.isNotEmpty()) {
            file = line
            if (line !in files) {
                files[line] = mutableMapOf()
            }
        }
    }
    return files
}

private fun finding(words: List<String>): Finding? {
    val place = words.first().split(":").mapNotNull { it.toIntOrNull() }
    if (place.size != 2 || words.size < 2) {
        return null
    }
    return Finding(words[1].trimEnd(':'), place[0], place[1])
}

private val ORDER = compareBy<Finding>({ it.rule }, { it.line }, { it.column })
private val WHITESPACE = Regex("\\s+")
