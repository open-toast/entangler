package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.types.long
import java.time.Duration

internal class Pulse(
    private val going: () -> Boolean
) : CliktCommand(name = "pulse") {
    private val busyMicros by argument(help = "Microseconds of every period to stay busy for").long()
    private val periodMicros by argument(help = "Microseconds from one busy stretch to the next").long()

    override fun help(context: Context): String =
        """
        Keeps one thread busy for part of every period, to test how much activity keeps the CPU from slowing down between checks.

        Runs until killed. With 0 busy microseconds it only wakes up once per period.
        """.trimIndent()

    override fun run() {
        val busy = Duration.ofNanos(busyMicros * NANOS_PER_MICRO)
        val rest = rest(busy, Duration.ofNanos(periodMicros * NANOS_PER_MICRO))
        while (going()) {
            spin(busy)
            pause(rest)
        }
    }
}

internal fun rest(busy: Duration, period: Duration): Duration =
    maxOf(Duration.ZERO, period - busy)

internal fun spin(time: Duration) {
    val until = System.nanoTime() + time.toNanos()
    while (System.nanoTime() < until) {
        Thread.onSpinWait()
    }
}

private const val NANOS_PER_MICRO = 1000L
