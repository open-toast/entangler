package com.toasttab.entangler.client

/** Formats [cells] as a Markdown table row. */
fun tableRow(cells: List<Any>): String =
    "| " + cells.joinToString(" | ") + " |"

/** Returns the lines of a Markdown table with [header], a separator, and one line for each row in [rows]. */
fun tableLines(header: List<Any>, rows: List<List<Any>>): List<String> =
    listOf(tableRow(header), "|" + "---|".repeat(header.size)) + rows.map { tableRow(it) }

/** Formats [header] and [rows] as a Markdown table followed by a blank line. */
fun table(header: List<Any>, rows: List<List<Any>>): String =
    tableLines(header, rows).joinToString("") { "$it\n" } + "\n"
