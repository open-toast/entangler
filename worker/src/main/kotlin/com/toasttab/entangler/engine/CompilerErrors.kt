package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.CompileError

internal fun compilerFindings(errors: List<CompileError>, generating: Boolean): List<Finding> {
    val unresolved = errors.filter { error -> UNGENERATED.any(error.kind::startsWith) }.mapTo(mutableSetOf()) { it.line }
    return errors.filter { !generating || it.line !in unresolved }
        .map { Finding(COMPILER, it.kind, it.message.replace(LINE_BREAKS, " ").take(MESSAGE_LENGTH), it.line, it.column) }
        .sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
}

private const val COMPILER = "kotlin"

private val UNGENERATED = listOf("UNRESOLVED", "MISSING_DEPENDENCY")
private val LINE_BREAKS = Regex("\\s*\\R\\s*")
private const val MESSAGE_LENGTH = 240
