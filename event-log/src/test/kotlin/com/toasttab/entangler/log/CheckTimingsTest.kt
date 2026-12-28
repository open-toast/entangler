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

package com.toasttab.entangler.log

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val TIMED =
    """{"analyses":[{"analyzer":"lint","outcome":"OK","cached":false,"runMicros":2,"totalMicros":3,"note":null,"found":["1:2 R m"]}]}"""
private const val REFUSED = """{"error":"outside a checkout"}"""

class CheckTimingsTest {
    @Test
    fun `prints all analysis fields and no extra fields in the reply`() {
        val timed = CheckTimings(listOf(TimedAnalysis("lint", "OK", false, 2, 3, null, listOf("1:2 R m"))))

        assertThat(timed.print()).isEqualTo(TIMED)
        assertThat(CheckTimings(error = "outside a checkout").print()).isEqualTo(REFUSED)
    }

    @Test
    fun `reads printed replies unchanged and returns null for invalid replies`() {
        assertThat(CheckTimings.read(TIMED)?.print()).isEqualTo(TIMED)
        assertThat(CheckTimings.read(REFUSED)?.error).isEqualTo("outside a checkout")
        assertThat(CheckTimings.read("{}")).isEqualTo(CheckTimings())
        assertThat(CheckTimings.read("""{"analyses":3}""")).isNull()
        assertThat(CheckTimings.read("not JSON")).isNull()
    }
}
