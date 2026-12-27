package com.toasttab.entangler.evals

import java.math.BigDecimal
import java.math.RoundingMode

internal fun fixed(value: Double, places: Int): String {
    val text = BigDecimal(value).setScale(places, RoundingMode.HALF_EVEN).toPlainString()
    return if (value < 0 && !text.startsWith("-")) "-$text" else text
}

internal fun rounded(value: Double, places: Int): Double =
    fixed(value, places).toDouble()

internal fun dollars(value: Double?): String =
    if (value == null) "no rate" else "$" + fixed(value, 2)

internal fun median(values: List<Double>): Double {
    check(values.isNotEmpty()) { "no median of no values" }
    val sorted = values.sorted()
    val half = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[half] else (sorted[half - 1] + sorted[half]) / 2
}

internal fun table(header: List<String>, lines: List<List<Any>>): String =
    (listOf(row(header), "|" + "---|".repeat(header.size)) + lines.map { row(it) }).joinToString("") { "$it\n" } + "\n"

private fun row(cells: List<Any>): String =
    "| " + cells.joinToString(" | ") + " |"
