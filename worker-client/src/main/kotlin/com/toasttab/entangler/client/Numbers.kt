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
