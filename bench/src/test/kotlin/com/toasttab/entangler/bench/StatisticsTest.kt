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

package com.toasttab.entangler.bench

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class StatisticsTest {
    @Test
    fun `the median of no values is 0`() {
        assertThat(median(listOf(4.0, 1.0, 2.0, 3.0))).isEqualTo(2.5)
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
    fun `returns the block's result and elapsed time from the clock`() {
        val time = FakeTime()

        val (millis, result) =
            time.timed {
                time.pass(Duration.ofNanos(5_250_000))
                "done"
            }

        assertThat(result).isEqualTo("done")
        assertThat(millis).isEqualTo(5.25)
        assertThat(time.millisSince(0)).isEqualTo(5.25)
    }
}
