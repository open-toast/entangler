package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.BaselineIndex
import com.toasttab.entangler.analyzer.api.baselineSpans
import com.toasttab.entangler.analyzer.api.find

internal fun lintBaseline(bytes: ByteArray): BaselineIndex {
    val spans =
        baselineSpans(bytes, { issue(bytes, it) }, ISSUE_CLOSE) { at, end ->
            generateSequence(bytes.find(FILE, at)) {
                bytes.find(FILE, it + FILE.size)
            }.takeWhile { it in at..<end }.mapNotNull { file ->
                val close = bytes.find(QUOTE, file + FILE.size)
                if (close < 0) null else bytes.decodeToString(file + FILE.size, close).substringAfterLast('/')
            }.toSet()
        }
    val headEnd = issue(bytes, 0).takeIf { it >= 0 } ?: bytes.find(ISSUES_CLOSE, 0).takeIf { it >= 0 } ?: bytes.size
    return BaselineIndex(bytes.copyOf(headEnd), LINT_TAIL, spans)
}

private fun issue(bytes: ByteArray, from: Int): Int {
    var at = bytes.find(ISSUE_OPEN, from)
    while (at >= 0 && bytes.getOrNull(at + ISSUE_OPEN.size)?.toInt()?.toChar()?.isWhitespace() != true) {
        at = bytes.find(ISSUE_OPEN, at + 1)
    }
    return at
}

private val QUOTE = "\"".toByteArray()
private val ISSUE_OPEN = "<issue".toByteArray()
private val ISSUE_CLOSE = "</issue>".toByteArray()
private val ISSUES_CLOSE = "</issues>".toByteArray()
private val FILE = " file=\"".toByteArray()
private val LINT_TAIL = "</issues>\n".toByteArray()
