package com.toasttab.entangler.engine

internal sealed interface Formatting {
    data object NotCovered : Formatting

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

internal fun Plan.formatting(): Formatting =
    (this as? Plan.Skip)?.let { Formatting.Unable(it.reason) } ?: Formatting.NotCovered

internal const val UNFORMATTED = "format"

internal const val SHOWN_LENGTH = 240

internal fun rewritten(analyzer: String, by: String, content: String, formatted: String): Finding? {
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
