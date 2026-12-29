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

package com.toasttab.entangler.rules

import com.google.common.truth.Truth.assertThat
import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Test

private val DASH = Char(0x2014)

private fun lines(code: String): List<Int> =
    NoEmDash(Config.empty).lint(code, compile = false).map { it.entity.location.source.line }

class NoEmDashTest {
    @Test
    fun `reports em dashes in line comments, block comments and KDoc`() {
        val code =
            """
            // one $DASH two
            val first = 1

            /* one $DASH two */
            val second = 2

            /**
             * One $DASH two.
             */
            val third = 3
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1, 4, 7).inOrder()
    }

    @Test
    fun `reports a string only once even if it has several em dashes`() {
        val code =
            """
            val plain = "one $DASH two $DASH three"
            val raw = ${"\"\"\""}one $DASH two${"\"\"\""}
            val template = "${'$'}{plain.length} $DASH"
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1, 2, 3).inOrder()
    }

    @Test
    fun `ignores hyphens, en dashes and em dashes built from a code point`() {
        val code =
            """
            // one - two ${Char(0x2013)} three
            val dash = Char(0x2014)
            val text = "one - two"
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }
}
