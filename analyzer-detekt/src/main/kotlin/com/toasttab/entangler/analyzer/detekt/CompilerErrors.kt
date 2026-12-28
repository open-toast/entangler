package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.COMPILER
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.tool.CompileError

/**
 * When [generating] is true, filtering out just the lines with unresolved references can leave spurious errors elsewhere in
 * the file. Missing generated code can prevent the compiler from inferring types on other lines.
 */
internal fun compilerFindings(errors: List<CompileError>, generating: Boolean): List<Finding> {
    if (generating && errors.any { error -> UNGENERATED.any(error.kind::startsWith) }) {
        return emptyList()
    }
    return errors
        .map { Finding(COMPILER, it.kind, it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH), it.line, it.column) }
        .sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
}

private val UNGENERATED = listOf("UNRESOLVED", "MISSING_DEPENDENCY")

internal val LINE_BREAKS = Regex("\\s*\\R\\s*")
