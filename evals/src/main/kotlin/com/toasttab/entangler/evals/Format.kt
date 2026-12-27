package com.toasttab.entangler.evals

import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.medianOrNull

internal fun rounded(value: Double, places: Int): Double =
    value.fixed(places).toDouble()

internal fun dollars(value: Double?): String =
    if (value == null) "no rate" else "$" + value.fixed(2)

internal fun median(values: List<Double>): Double =
    values.medianOrNull() ?: error("no median of no values")
