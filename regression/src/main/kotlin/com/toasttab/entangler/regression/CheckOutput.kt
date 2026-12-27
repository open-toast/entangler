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
    var analyzers = mutableMapOf<String, Analysis>()
    var analyzer = ""
    for (line in output.lines()) {
        val words = line.trim().split(WHITESPACE)
        if (line.startsWith("    ")) {
            val finding = finding(words) ?: continue
            analyzers.computeIfPresent(analyzer) { _, analysis -> analysis.copy(findings = analysis.findings + finding) }
        } else if (line.startsWith("  ")) {
            analyzer = words.first()
            analyzers[analyzer] = Analysis(line, words.getOrElse(1) { "" }, emptySet())
        } else if (line.isNotEmpty()) {
            analyzers = files.getOrPut(line) { mutableMapOf() }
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
