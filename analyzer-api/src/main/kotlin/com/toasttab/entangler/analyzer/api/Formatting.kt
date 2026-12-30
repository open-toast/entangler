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

package com.toasttab.entangler.analyzer.api

/** The result of formatting a file. */
sealed interface Formatting {
    /** A formatting result indicating that no formatter in the build covers the file. */
    data object NotCovered : Formatting

    /** A formatting failure for a file the formatter supports. The cause is given by [reason]. */
    class Unable(
        val reason: String
    ) : Formatting

    /**
     * The formatted file and any errors the formatter couldn't fix.
     *
     * @property content the file contents after formatting
     * @property uncorrected errors the formatter couldn't fix, with positions in [content]
     */
    class Done(
        val content: String,
        val uncorrected: List<Finding>
    ) : Formatting {
        /** Returns each uncorrected error followed by the corresponding line of [content] if it's available and nonblank. */
        fun uncorrectedLines(): List<String> {
            val formatted = content.lines()
            return uncorrected.flatMap { error ->
                val line = formatted.getOrNull(error.line - 1)?.trim()?.take(SHOWN_LENGTH)?.takeIf { it.isNotEmpty() }
                listOfNotNull("${error.rule}: ${error.message.take(SHOWN_LENGTH)}", line?.let { "  $it" })
            }
        }
    }
}

/**
 * Returns the formatting result when the plan sets up no formatter. A skipped plan returns [Formatting.Unable] with the reason for
 * skipping. Other plans return [Formatting.NotCovered].
 */
fun Plan.formatting(): Formatting =
    (this as? Plan.Skip)?.let { Formatting.Unable(it.reason) } ?: Formatting.NotCovered

/** The rule ID for findings that flag files the formatter would change. */
const val UNFORMATTED = "format"

/** The maximum number of characters to show from a line or message. */
const val SHOWN_LENGTH = 240

/**
 * Returns a finding for the first line [by] would change, showing the new text or indicating a deletion. Returns null if
 * [formatted] and [content] are identical.
 */
fun rewritten(analyzer: String, by: String, content: String, formatted: String): Finding? {
    if (formatted == content) {
        return null
    }
    val before = content.lines()
    val after = formatted.lines()
    val first = before.indices.firstOrNull { before[it] != after.getOrNull(it) } ?: before.size
    val reads = after.getOrNull(first)?.trim()?.take(SHOWN_LENGTH)
    val change = if (reads == null) "which it would remove" else "which would read: $reads"
    return Finding(analyzer, UNFORMATTED, "$by would rewrite this file, starting at this line, $change", first + 1, 0)
}
