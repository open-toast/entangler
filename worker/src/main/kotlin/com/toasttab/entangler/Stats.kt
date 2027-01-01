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

package com.toasttab.entangler

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.HdrHistogram.Histogram
import org.HdrHistogram.Recorder
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.useLines

internal open class Stats(
    private val log: Journal,
    private val clock: InstantSource,
    private val onError: (String, Throwable) -> Unit
) : AutoCloseable {
    private val series = ConcurrentHashMap<String, Recorder>()
    private val writing = ReentrantLock()

    open fun record(name: String, value: Long) {
        series.computeIfAbsent(name) { Recorder(SIGNIFICANT_DIGITS) }.recordValue(value.coerceAtLeast(0))
    }

    fun record(name: String, took: Duration) {
        record(name, took.toMicros())
    }

    fun flush() {
        writing.withLock {
            val at = clock.instant().toEpochMilli()
            try {
                for ((name, recorder) in series) {
                    val interval = recorder.intervalHistogram
                    if (interval.totalCount == 0L) {
                        continue
                    }
                    val line = Flushed(at, name, interval.totalCount, interval.mean, interval.maxValue, encode(interval))
                    log.append(Json.encodeToString(line))
                }
            } catch (failure: Exception) {
                onError("stats", failure)
            }
        }
    }

    fun report(window: Duration): String =
        writing.withLock { table(window) }

    private fun table(window: Duration): String {
        val files = log.files()
        if (files.isEmpty()) {
            return "no stats recorded yet\n"
        }
        val since = clock.instant() - window
        val merged = sortedMapOf<String, Histogram>()
        for (file in files) {
            file.useLines { lines ->
                lines.mapNotNull(::flushed).filter { Instant.ofEpochMilli(it.at) > since }.forEach { line ->
                    merged.getOrPut(line.series) { Histogram(SIGNIFICANT_DIGITS) }.add(decode(line.histogram))
                }
            }
        }
        return buildString {
            append("| Series | Values | Mean | p50 | p90 | p99 | Highest |\n|---|---|---|---|---|---|---|\n")
            for ((name, histogram) in merged) {
                val shown = listOf(histogram.mean, histogram.at(50.0), histogram.at(90.0), histogram.at(99.0), histogram.maxValue.toDouble())
                val cells =
                    when {
                        histogram.maxValue <= 1 -> shown.map { "" }
                        MICROS in name -> shown.map { "%.1f".format(Locale.ROOT, it / MICROS_PER_MILLI) }
                        else -> shown.map { "%.0f".format(Locale.ROOT, it) }
                    }
                append("| ${name.replace(MICROS, MILLIS).replace("|", ", ")} | ${histogram.totalCount} | ${cells.joinToString(" | ")} |\n")
            }
        }
    }

    override fun close() {
        flush()
    }

    private fun flushed(line: String): Flushed? =
        try {
            LINES.decodeFromString<Flushed>(line)
        } catch (_: SerializationException) {
            null
        }

    private fun encode(histogram: Histogram): String {
        val buffer = ByteBuffer.allocate(histogram.neededByteBufferCapacity)
        return Base64.getEncoder().encodeToString(buffer.array().copyOf(histogram.encodeIntoCompressedByteBuffer(buffer)))
    }

    private fun decode(text: String): Histogram =
        Histogram.decodeFromCompressedByteBuffer(ByteBuffer.wrap(Base64.getDecoder().decode(text)), 0)

    private fun Histogram.at(percentile: Double): Double =
        getValueAtPercentile(percentile).toDouble()
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private class Flushed(
    @EncodeDefault val at: Long = 0,
    @EncodeDefault val series: String = "",
    @EncodeDefault val count: Long = 0,
    @EncodeDefault val mean: Double = 0.0,
    @EncodeDefault val highest: Long = 0,
    @EncodeDefault val histogram: String = "",
)

private val LINES =
    Json {
        ignoreUnknownKeys = true
    }
private const val SIGNIFICANT_DIGITS = 2
private const val MICROS = " µs"
private const val MILLIS = " ms"
