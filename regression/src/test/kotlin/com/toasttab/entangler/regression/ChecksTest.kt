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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ChecksTest {
    private val printed = mutableListOf<String>()
    private val checks = Checks(printed::add)

    @Test
    fun `prints ok without details for a passing check`() {
        assertThat(checks.expect(true, "the worker answers", "pid 1")).isTrue()

        assertThat(printed).containsExactly("ok    the worker answers")
    }

    @Test
    fun `prints FAIL with details indented below the failed check`() {
        assertThat(checks.expect(false, "the worker answers", "no reply\nafter 5 s\n\n")).isFalse()

        assertThat(printed).containsExactly("FAIL  the worker answers", "        no reply", "        after 5 s").inOrder()
    }

    @Test
    fun `limits details to 12 lines of 200 characters each`() {
        checks.expect(false, "short", (1..20).joinToString("\n") { "$it" + "x".repeat(300) })

        assertThat(printed).hasSize(13)
        assertThat(printed[1]).isEqualTo("        1" + "x".repeat(199))
        assertThat(printed.last()).startsWith("        12x")
    }

    @Test
    fun `prints a blank line when a failure has no details`() {
        checks.expect(false, "nothing to show")

        assertThat(printed).containsExactly("FAIL  nothing to show", "        ").inOrder()
    }

    @Test
    fun `uses the string representation of non-text details`() {
        checks.expect(false, "both report it", listOf(true, false))

        assertThat(printed).containsExactly("FAIL  both report it", "        [true, false]").inOrder()
    }

    @Test
    fun `prints all held and exits with 0 when all checks pass`() {
        checks.expect(true, "one")
        checks.expect(true, "two")

        assertThat(checks.finish()).isEqualTo(0)
        assertThat(printed.last()).isEqualTo("all held")
    }

    @Test
    fun `prints all held and exits with 0 when there are no checks`() {
        assertThat(checks.finish()).isEqualTo(0)
        assertThat(printed).containsExactly("all held")
    }

    @Test
    fun `prints the failure count and exits with 1 if any check fails`() {
        checks.expect(false, "one")
        checks.expect(true, "two")
        checks.expect(false, "three")

        assertThat(checks.finish()).isEqualTo(1)
        assertThat(printed.last()).isEqualTo("2 did not hold")
    }

    @Test
    fun `parses check results and failure details from command output`() {
        checks.expect(true, "the worker answers")
        checks.expect(false, "the file passes", "detekt FINDINGS\n  3:1 MagicNumber")
        checks.print("      findings told: 2")
        checks.expect(true, "the worker stopped")
        checks.finish()

        assertThat(outcomes(printed.joinToString("\n")))
            .containsExactly(
                Outcome("the worker answers", true, ""),
                Outcome("the file passes", false, "detekt FINDINGS\n  3:1 MagicNumber"),
                Outcome("the worker stopped", true, ""),
            )
            .inOrder()
    }
}
