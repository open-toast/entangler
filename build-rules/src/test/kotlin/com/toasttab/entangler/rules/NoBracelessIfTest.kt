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

private fun lines(code: String): List<Int> =
    NoBracelessIf(Config.empty).lint(code, compile = false).map { it.entity.location.source.line }

class NoBracelessIfTest {
    @Test
    fun `reports a braceless if at its body when it has no else`() {
        val code =
            """
            fun first(names: List<String>): String? {
                if (names.isEmpty()) return null
                if (names.size > 1)
                    println(names)
                return names.first()
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(2, 4).inOrder()
    }

    @Test
    fun `reports the last if in a chain if it lacks braces and an else`() {
        val code =
            """
            fun first(names: List<String>) {
                if (names.isEmpty()) {
                    println("none")
                } else if (names.size > 1) println(names)
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(4)
    }

    @Test
    fun `ignores an if with braces or an else`() {
        val code =
            """
            fun first(names: List<String>): String? {
                if (names.isEmpty()) {
                    return null
                }
                val count = if (names.size > 1) "several" else "one"
                return count + names.first()
            }
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }
}
