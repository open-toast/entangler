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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NumbersTest {
    @Test
    fun `formats the nearest value with ties rounded to even`() {
        assertThat(0.125.fixed(2)).isEqualTo("0.12")
        assertThat(6.25.fixed(1)).isEqualTo("6.2")
        assertThat(0.5.fixed(0)).isEqualTo("0")
        assertThat(1.5.fixed(0)).isEqualTo("2")
        assertThat(2.5.fixed(0)).isEqualTo("2")
        assertThat(3.5.fixed(0)).isEqualTo("4")
        assertThat(1234.5678.fixed(1)).isEqualTo("1234.6")
        assertThat(1234.0.fixed(1)).isEqualTo("1234.0")
    }

    @Test
    fun `rounds apparent ties using the exact value`() {
        assertThat(2.675.fixed(2)).isEqualTo("2.67")
        assertThat(1.005.fixed(2)).isEqualTo("1.00")
        assertThat(6.35.fixed(1)).isEqualTo("6.3")
        assertThat(0.05.fixed(1)).isEqualTo("0.1")
    }

    @Test
    fun `negative values rounded to zero keep their sign but zero has none`() {
        assertThat((-0.5).fixed(0)).isEqualTo("-0")
        assertThat((-1.5).fixed(0)).isEqualTo("-2")
        assertThat(0.0.fixed(2)).isEqualTo("0.00")
    }

    @Test
    fun `prints nonfinite values unchanged and the largest finite value in fixed form`() {
        assertThat(Double.NaN.fixed(1)).isEqualTo("NaN")
        assertThat(Double.POSITIVE_INFINITY.fixed(0)).isEqualTo("Infinity")
        assertThat(Double.MAX_VALUE.fixed(0)).startsWith("17976931348623157")
    }

    @Test
    fun `median returns the middle value, averages the middle pair or returns null for empty input`() {
        assertThat(listOf(3.0, 1.0, 2.0).medianOrNull()).isEqualTo(2.0)
        assertThat(listOf(4.0, 1.0, 3.0, 2.0).medianOrNull()).isEqualTo(2.5)
        assertThat(listOf(7.0).medianOrNull()).isEqualTo(7.0)
        assertThat(emptyList<Double>().medianOrNull()).isNull()
    }
}
