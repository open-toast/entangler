package com.toasttab.entangler.client

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Formats the number with [digits] decimal places, rounding to the nearest value and breaking ties to even. Negative numbers
 * that round to zero keep their sign. Non-finite numbers print unchanged.
 */
fun Double.fixed(digits: Int): String {
    if (!isFinite()) {
        return toString()
    }
    val text = BigDecimal(this).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    return if (this < 0 && !text.startsWith("-")) "-$text" else text
}

/** Returns the middle value in sorted order, the mean of the two middle values for an even count, or null for an empty list. */
fun List<Double>.medianOrNull(): Double? {
    val ordered = sorted()
    val middle = ordered.size / 2
    return when {
        ordered.isEmpty() -> null
        ordered.size % 2 == 1 -> ordered[middle]
        else -> (ordered[middle - 1] + ordered[middle]) / 2
    }
}
