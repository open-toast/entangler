package com.toasttab.entangler.bench

import java.time.Duration

internal interface Time {
    fun nanos(): Long

    fun pause(time: Duration)
}

internal object SystemTime : Time {
    override fun nanos(): Long =
        System.nanoTime()

    override fun pause(time: Duration) {
        if (time.isPositive) {
            Thread.sleep(time)
        }
    }
}

internal inline fun <T> Time.timed(block: () -> T): Pair<Double, T> {
    val began = nanos()
    val result = block()
    return millisSince(began) to result
}

internal fun Time.millisSince(began: Long): Double =
    (nanos() - began) / NANOS_PER_MILLI

internal fun seconds(value: Double): Duration =
    Duration.ofNanos((value * NANOS_PER_SECOND).toLong())

private const val NANOS_PER_MILLI = 1_000_000.0
private const val NANOS_PER_SECOND = 1_000_000_000.0
