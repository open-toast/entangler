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
    NoCompanionInTest(Config.empty).lint(code, compile = false).map { it.entity.location.source.line }

class NoCompanionInTestTest {
    @Test
    fun `reports both named and unnamed companion objects`() {
        val code =
            """
            class FirstTest {
                companion object {
                    const val LIMIT = 3
                }
            }

            class SecondTest {
                companion object Fixtures
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(2, 8).inOrder()
    }

    @Test
    fun `ignores companion objects with a static declaration`() {
        val code =
            """
            import org.junit.jupiter.api.AfterAll

            class FirstTest {
                companion object {
                    @JvmStatic
                    @AfterAll
                    fun stop() = Unit
                }
            }
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `reports a test companion object even with an AfterAll method`() {
        val code =
            """
            import org.junit.jupiter.api.AfterAll

            class FirstTest {
                companion object {
                    @AfterAll
                    fun stop() = Unit
                }
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(4)
    }

    @Test
    fun `reports a test companion in a class nested inside an object`() {
        val code =
            """
            object Fixtures {
                class FirstTest {
                    companion object {
                        const val LIMIT = 3
                    }
                }
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(3)
    }

    @Test
    fun `ignores top-level constants and objects`() {
        val code =
            """
            private const val LIMIT = 3

            private object Fixtures

            class FirstTest {
                object Nested
            }
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }
}
