package com.toasttab.entangler

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.HdrHistogram.Histogram
import org.HdrHistogram.Recorder
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.useLines

internal class Stats(
    private val log: Journal,
    private val clock: InstantSource,
    private val onError: (String, Throwable) -> Unit
) : AutoCloseable {
    private class Series {
        val recorder = Recorder(SIGNIFICANT_DIGITS)
        var interval: Histogram? = null
    }

    private val series = ConcurrentHashMap<String, Series>()
    private val flushing = ReentrantLock()

    fun record(name: String, value: Long) {
        series.computeIfAbsent(name) { Series() }.recorder.recordValue(value.coerceAtLeast(0))
    }

    fun record(name: String, took: Duration) {
        record(name, took.toMicros())
    }

    fun flush() {
        flushing.withLock {
            val at = clock.instant().toEpochMilli()
            try {
                for ((name, entry) in series) {
                    val interval = entry.recorder.getIntervalHistogram(entry.interval).also { entry.interval = it }
                    if (interval.totalCount == 0L) {
                        continue
                    }
                    log.append(
                        buildJsonObject {
                            put("at", at)
                            put("series", name)
                            put("count", interval.totalCount)
                            put("mean", interval.mean)
                            put("highest", interval.maxValue)
                            put("histogram", encode(interval))
                        }
                    )
                }
            } catch (failure: Exception) {
                onError("stats", failure)
            }
        }
    }

    fun report(window: Duration): String {
        val files = log.files()
        if (files.isEmpty()) {
            return "no stats recorded yet\n"
        }
        val since = clock.instant() - window
        val merged = sortedMapOf<String, Histogram>()
        for (file in files) {
            file.useLines { lines ->
                lines.mapNotNull(::parseObject).filter { Instant.ofEpochMilli(it.long("at") ?: 0) > since }.forEach { line ->
                    merged.getOrPut(line.str("series").orEmpty()) { Histogram(SIGNIFICANT_DIGITS) }.add(decode(line.str("histogram").orEmpty()))
                }
            }
        }
        return buildString {
            append("| Series | Values | Mean | p50 | p90 | p99 | Highest |\n|---|---|---|---|---|---|---|\n")
            for ((name, histogram) in merged) {
                val scale = if (MICROS in name) 1_000.0 else 1.0
                val shown = listOf(histogram.mean, histogram.at(50.0), histogram.at(90.0), histogram.at(99.0), histogram.maxValue.toDouble())
                append("| ${name.replace(MICROS, MILLIS).replace("|", ", ")} | ${histogram.totalCount} | ")
                append(
                    shown.joinToString(" | ") {
                        if (histogram.maxValue <=
                            1
                        ) {
                            ""
                        } else if (scale == 1.0) {
                            "%.0f".format(it)
                        } else {
                            "%.1f".format(it / scale)
                        }
                    }
                )
                append(" |\n")
            }
        }
    }

    override fun close() {
        flush()
    }

    private fun encode(histogram: Histogram): String {
        val buffer = ByteBuffer.allocate(histogram.neededByteBufferCapacity)
        return Base64.getEncoder().encodeToString(buffer.array().copyOf(histogram.encodeIntoCompressedByteBuffer(buffer)))
    }

    private fun decode(text: String): Histogram =
        Histogram.decodeFromCompressedByteBuffer(ByteBuffer.wrap(Base64.getDecoder().decode(text)), 0).also { it.isAutoResize = true }

    private fun Histogram.at(percentile: Double): Double =
        getValueAtPercentile(percentile).toDouble()
}

private const val SIGNIFICANT_DIGITS = 2
private const val MICROS = " µs"
private const val MILLIS = " ms"
