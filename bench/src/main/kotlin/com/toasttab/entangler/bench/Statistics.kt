package com.toasttab.entangler.bench

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

internal fun median(values: List<Double>): Double {
    val ordered = values.sorted()
    val middle = ordered.size / 2
    return when {
        ordered.isEmpty() -> 0.0
        ordered.size % 2 == 1 -> ordered[middle]
        else -> (ordered[middle - 1] + ordered[middle]) / 2
    }
}

internal fun percentile(values: List<Double>, fraction: Double): Double {
    val ordered = values.sorted()
    return if (ordered.isEmpty()) 0.0 else ordered[minOf(ordered.size - 1, (ordered.size * fraction).toInt())]
}

internal fun spread(values: List<Double>, digits: Int = 0): String =
    "${median(values).fixed(digits)} / ${percentile(values, P90).fixed(digits)}"

internal fun Double.fixed(digits: Int): String =
    if (isFinite()) BigDecimal(this).setScale(digits, RoundingMode.HALF_EVEN).toPlainString() else toString()

internal fun <K> Map<K, Int>.mostCommon(limit: Int = Int.MAX_VALUE): List<Pair<K, Int>> =
    entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }

internal fun <K> MutableMap<K, Int>.count(key: K, by: Int = 1) {
    merge(key, by, Int::plus)
}

internal inline fun <T> timed(block: () -> T): Pair<Double, T> {
    val began = System.nanoTime()
    val result = block()
    return millisSince(began) to result
}

internal fun millisSince(began: Long): Double =
    (System.nanoTime() - began) / NANOS_PER_MILLI

internal fun pause(time: Duration) {
    if (time.isPositive) {
        Thread.sleep(time)
    }
}

internal fun seconds(value: Double): Duration =
    Duration.ofNanos((value * NANOS_PER_SECOND).toLong())

internal const val P90 = 0.9
internal const val P99 = 0.99
internal const val MICROS_PER_MILLI = 1000.0
private const val NANOS_PER_MILLI = 1_000_000.0
private const val NANOS_PER_SECOND = 1_000_000_000.0
