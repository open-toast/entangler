package com.toasttab.entangler

import java.time.Duration

internal fun monotonic(): Duration =
    Duration.ofNanos(System.nanoTime())

internal fun Duration.toMicros(): Long =
    toNanos() / NANOS_PER_MICRO

private const val NANOS_PER_MICRO = 1_000

internal const val MICROS_PER_MILLI = 1_000.0
