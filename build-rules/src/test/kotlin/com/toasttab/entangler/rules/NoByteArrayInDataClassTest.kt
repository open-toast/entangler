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

private fun messages(code: String): List<String> =
    NoByteArrayInDataClass(Config.empty).lint(code, compile = false).map { it.message }

class NoByteArrayInDataClassTest {
    @Test
    fun `reports each ByteArray constructor parameter by name in a data class`() {
        val code =
            """
            data class Blob(val name: String, val content: ByteArray, val digest: kotlin.ByteArray?)
            """.trimIndent()

        assertThat(messages(code))
            .containsExactly("content is a ByteArray in the data class Blob.", "digest is a ByteArray in the data class Blob.")
            .inOrder()
    }

    @Test
    fun `reports a ByteArray in a nested data class`() {
        val code =
            """
            class Store {
                data class Blob(val content: ByteArray)
            }
            """.trimIndent()

        assertThat(messages(code)).containsExactly("content is a ByteArray in the data class Blob.")
    }

    @Test
    fun `ignores ByteArray in a non-data class`() {
        val code =
            """
            class Blob(val content: ByteArray)
            """.trimIndent()

        assertThat(messages(code)).isEmpty()
    }

    @Test
    fun `ignores data classes without ByteArray parameters`() {
        val code =
            """
            data class Blob(val name: String, val content: List<Byte>) {
                fun bytes(): ByteArray = content.toByteArray()
            }
            """.trimIndent()

        assertThat(messages(code)).isEmpty()
    }
}
