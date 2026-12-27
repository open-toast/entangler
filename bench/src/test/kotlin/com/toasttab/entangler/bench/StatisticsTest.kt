package com.toasttab.entangler.bench

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class StatisticsTest {
    @Test
    fun `median uses the middle value or averages the middle pair`() {
        assertThat(median(listOf(3.0, 1.0, 2.0))).isEqualTo(2.0)
        assertThat(median(listOf(4.0, 1.0, 2.0, 3.0))).isEqualTo(2.5)
        assertThat(median(listOf(7.0))).isEqualTo(7.0)
        assertThat(median(emptyList())).isEqualTo(0.0)
    }

    @Test
    fun `looks up percentiles by position in sorted values`() {
        val values = (10 downTo 1).map { it.toDouble() }

        assertThat(percentile(values, 0.5)).isEqualTo(6.0)
        assertThat(percentile(values, P90)).isEqualTo(10.0)
        assertThat(percentile(values, P99)).isEqualTo(10.0)
        assertThat(percentile(listOf(1.0, 2.0, 3.0), P90)).isEqualTo(3.0)
        assertThat(percentile(emptyList(), P90)).isEqualTo(0.0)
    }

    @Test
    fun `reports the median and 90th percentile as the spread`() {
        assertThat(spread(listOf(1.0, 2.0, 3.0))).isEqualTo("2 / 3")
        assertThat(spread(listOf(1.0, 2.0, 3.0), 1)).isEqualTo("2.0 / 3.0")
        assertThat(spread(emptyList())).isEqualTo("0 / 0")
    }

    @Test
    fun `rounds to the nearest number with ties to even`() {
        assertThat(6.25.fixed(1)).isEqualTo("6.2")
        assertThat(6.35.fixed(1)).isEqualTo("6.3")
        assertThat(0.5.fixed(0)).isEqualTo("0")
        assertThat(1.5.fixed(0)).isEqualTo("2")
        assertThat(2.675.fixed(2)).isEqualTo("2.67")
        assertThat(1234.0.fixed(1)).isEqualTo("1234.0")
        assertThat(Double.NaN.fixed(1)).isEqualTo("NaN")
    }

    @Test
    fun `sorts by descending count and breaks ties by first appearance`() {
        val counts = linkedMapOf<String, Int>()
        counts.count("a")
        counts.count("b", 3)
        counts.count("c")
        counts.count("c", 2)

        assertThat(counts.mostCommon()).containsExactly("b" to 3, "c" to 3, "a" to 1).inOrder()
        assertThat(counts.mostCommon(1)).containsExactly("b" to 3)
    }

    @Test
    fun `accepts fractional seconds`() {
        assertThat(seconds(1.5)).isEqualTo(Duration.ofMillis(1500))
        assertThat(seconds(0.0)).isEqualTo(Duration.ZERO)
    }

    @Test
    fun `returns the block's result and elapsed time`() {
        val (millis, result) = timed { spin(Duration.ofMillis(5)).let { "done" } }

        assertThat(result).isEqualTo("done")
        assertThat(millis).isAtLeast(5.0)
        assertThat(millisSince(System.nanoTime())).isLessThan(1000.0)
    }

    @Test
    fun `skips sleep for zero or negative durations`() {
        val (millis) = timed { listOf(Duration.ZERO, Duration.ofSeconds(-5)).forEach { pause(it) } }

        assertThat(millis).isLessThan(1000.0)
        assertThat(timed { pause(Duration.ofMillis(20)) }.first).isAtLeast(20.0)
    }
}
