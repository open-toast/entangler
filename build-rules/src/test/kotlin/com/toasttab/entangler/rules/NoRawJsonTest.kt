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
    NoRawJson(Config.empty).lint(code, compile = false).map { it.entity.location.source.line }

class NoRawJsonTest {
    @Test
    fun `reports imported tree types and builders at the use site only`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive
            import kotlinx.serialization.json.buildJsonArray
            import kotlinx.serialization.json.buildJsonObject

            fun empty(): JsonObject =
                buildJsonObject {}

            fun none() =
                buildJsonArray {}

            fun text(element: JsonElement) =
                (element as? JsonPrimitive)?.content ?: JsonArray(emptyList()).toString()
            """.trimIndent()

        assertThat(lines(code)).containsExactly(8, 9, 12, 14, 15, 15).inOrder()
    }

    @Test
    fun `reports uses of tree types imported by alias or wildcard`() {
        val renamed =
            """
            import kotlinx.serialization.json.JsonObject as Tree

            fun size(json: Tree): Int = json.size
            """.trimIndent()
        val whole =
            """
            import kotlinx.serialization.json.*

            fun size(json: JsonObject): Int = json.size
            """.trimIndent()

        assertThat(listOf(renamed, whole).map(::lines)).containsExactly(listOf(3), listOf(3)).inOrder()
    }

    @Test
    fun `skips uses inside a permitted declaration but reports neighboring uses`() {
        val code =
            """
            import kotlinx.serialization.json.JsonObject

            @Suppress("NoRawJson")
            fun size(json: JsonObject): Int = json.size

            fun keys(json: JsonObject): Set<String> = json.keys
            """.trimIndent()

        assertThat(lines(code)).containsExactly(6)
    }

    @Test
    fun `reports fully qualified tree types`() {
        val code =
            """
            fun size(json: kotlinx.serialization.json.JsonObject): Int = json.size

            fun all(): List<kotlinx.serialization.json.JsonElement> = emptyList()
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1, 3).inOrder()
    }

    @Test
    fun `reports fully qualified builder calls`() {
        val code =
            """
            val empty = kotlinx.serialization.json.buildJsonObject {}
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1)
    }

    @Test
    fun `reports parsing text into a tree`() {
        val code =
            """
            import kotlinx.serialization.json.Json

            val parsed = Json.parseToJsonElement("{}")
            """.trimIndent()

        assertThat(lines(code)).containsExactly(3)
    }

    @Test
    fun `ignores decoding text into a serializable class`() {
        val code =
            """
            import kotlinx.serialization.Serializable
            import kotlinx.serialization.json.Json

            @Serializable
            class Put(val to: String)

            class JsonObject

            val put = Json.decodeFromString(Put.serializer(), "{}")
            val own = JsonObject()
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }
}
