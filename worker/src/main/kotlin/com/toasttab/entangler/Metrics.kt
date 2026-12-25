package com.toasttab.entangler

import org.HdrHistogram.Histogram
import org.HdrHistogram.Recorder
import java.nio.ByteBuffer
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

internal class Metrics(
    directory: Path,
    private val retainDays: Long,
    private val now: () -> Long,
    private val onError: (String, Throwable) -> Unit
) : AutoCloseable {
    private class Series {
        val recorder = Recorder(SIGNIFICANT_DIGITS)
        var interval: Histogram? = null
    }

    private class Store(
        val connection: Connection
    ) {
        val select: PreparedStatement = connection.prepareStatement("SELECT name, histogram FROM series WHERE hour = ?")
        val upsert: PreparedStatement =
            connection.prepareStatement(
                "INSERT INTO series (hour, name, count, mean, highest, histogram) VALUES (?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (hour, name) DO UPDATE SET count = excluded.count, mean = excluded.mean, highest = excluded.highest, histogram = excluded.histogram"
            )
        val expire: PreparedStatement = connection.prepareStatement("DELETE FROM series WHERE hour < ?")
    }

    private val file = directory.resolve("metrics.sqlite")
    private val series = ConcurrentHashMap<String, Series>()
    private val totals = mutableMapOf<String, Histogram>()
    private val flushing = ReentrantLock()
    private var hour = -1L
    private var store: Store? = null
    private var failures = 0

    fun record(name: String, value: Long) {
        series.computeIfAbsent(name) { Series() }.recorder.recordValue(value.coerceAtLeast(0))
    }

    fun flush() {
        flushing.withLock {
            if (failures >= FAILURE_LIMIT) {
                return
            }
            try {
                write(store ?: open().also { store = it })
                failures = 0
            } catch (failure: Exception) {
                failures++
                onError("metrics", failure)
            }
        }
    }

    fun report(hours: Long): String {
        if (!file.exists()) {
            return "no metrics recorded yet\n"
        }
        val merged = sortedMapOf<String, Histogram>()
        DriverManager.getConnection("jdbc:sqlite:$file").use { reading ->
            reading.prepareStatement("SELECT name, histogram FROM series WHERE hour > ?").use { select ->
                select.setLong(1, now() / HOUR_MILLIS - hours)
                select.executeQuery().use { rows ->
                    while (rows.next()) {
                        merged.getOrPut(rows.getString(1)) { Histogram(SIGNIFICANT_DIGITS) }.add(decode(rows.getBytes(2)))
                    }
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
        flushing.withLock {
            store?.connection?.close()
            store = null
        }
    }

    private fun write(store: Store) {
        val current = now() / HOUR_MILLIS
        if (current != hour) {
            totals.clear()
            store.select.setLong(1, current)
            store.select.executeQuery().use { rows ->
                while (rows.next()) {
                    totals[rows.getString(1)] = decode(rows.getBytes(2))
                }
            }
            store.expire.setLong(1, current - retainDays * HOURS_PER_DAY)
            store.expire.executeUpdate()
            store.connection.commit()
            hour = current
        }
        var changed = false
        for ((name, entry) in series) {
            val interval = entry.recorder.getIntervalHistogram(entry.interval).also { entry.interval = it }
            if (interval.totalCount == 0L) {
                continue
            }
            val total = totals.getOrPut(name) { Histogram(SIGNIFICANT_DIGITS) }
            total.add(interval)
            store.upsert.setLong(1, current)
            store.upsert.setString(2, name)
            store.upsert.setLong(3, total.totalCount)
            store.upsert.setDouble(4, total.mean)
            store.upsert.setLong(5, total.maxValue)
            store.upsert.setBytes(6, encode(total))
            store.upsert.addBatch()
            changed = true
        }
        if (changed) {
            store.upsert.executeBatch()
            store.connection.commit()
        }
    }

    private fun open(): Store {
        file.parent.createDirectories()
        val connection = DriverManager.getConnection("jdbc:sqlite:$file")
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA journal_mode = WAL")
                statement.execute("PRAGMA synchronous = NORMAL")
                statement.execute("PRAGMA busy_timeout = 2000")
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS series (hour INTEGER NOT NULL, name TEXT NOT NULL, count INTEGER NOT NULL, " +
                        "mean REAL NOT NULL, highest INTEGER NOT NULL, histogram BLOB NOT NULL, PRIMARY KEY (hour, name)) WITHOUT ROWID"
                )
            }
            connection.autoCommit = false
            return Store(connection)
        } catch (failure: Exception) {
            connection.close()
            throw failure
        }
    }

    private fun encode(histogram: Histogram): ByteArray {
        val buffer = ByteBuffer.allocate(histogram.neededByteBufferCapacity)
        return buffer.array().copyOf(histogram.encodeIntoCompressedByteBuffer(buffer))
    }

    private fun decode(bytes: ByteArray): Histogram =
        Histogram.decodeFromCompressedByteBuffer(ByteBuffer.wrap(bytes), 0).also { it.isAutoResize = true }

    private fun Histogram.at(percentile: Double): Double =
        getValueAtPercentile(percentile).toDouble()
}

private const val SIGNIFICANT_DIGITS = 2
private const val HOUR_MILLIS = 3_600_000L
private const val HOURS_PER_DAY = 24L
private const val FAILURE_LIMIT = 5
private const val MICROS = " µs"
private const val MILLIS = " ms"
