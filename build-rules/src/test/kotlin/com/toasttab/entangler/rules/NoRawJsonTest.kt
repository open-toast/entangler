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

private fun findings(code: String) =
    NoRawJson(Config.empty).lint(code, compile = false)

private fun lines(code: String): List<Int> =
    findings(code).map { it.entity.location.source.line }

class NoRawJsonTest {
    @Test
    fun `allows tree types in declarations, type arguments and supertype members`() {
        val code =
            """
            import kotlinx.serialization.Serializable
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonNull
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive

            @Serializable
            class Call(val input: JsonObject? = null, val rest: Map<String, JsonElement> = emptyMap())

            interface Parser {
                fun project(section: JsonObject): Any

                fun items(array: JsonArray): List<JsonPrimitive>
            }

            class Kept(private val sections: List<JsonObject>) : Parser {
                var last: JsonElement? = null

                override fun project(section: JsonObject): Any =
                    section

                override fun items(array: JsonArray): List<JsonPrimitive> =
                    emptyList()
            }

            fun absent(): JsonNull? =
                null

            fun named(full: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement =
                full
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `allows passing and storing trees and converting between trees and classes`() {
        val code =
            """
            import kotlinx.serialization.DeserializationStrategy
            import kotlinx.serialization.Serializable
            import kotlinx.serialization.json.Json
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.decodeFromJsonElement
            import kotlinx.serialization.json.encodeToJsonElement

            @Serializable
            class Put(val to: String)

            fun <T> decode(shape: DeserializationStrategy<T>, input: JsonObject): T =
                Json.decodeFromJsonElement(shape, input)

            fun put(input: JsonObject): Put =
                decode(Put.serializer(), input)

            fun read(element: JsonElement): Put =
                Json.decodeFromJsonElement<Put>(element)

            fun tree(put: Put): JsonElement =
                Json.encodeToJsonElement(put)

            fun all(inputs: List<JsonObject>): List<Put> =
                inputs.map(::put)

            fun printed(input: JsonObject): String =
                input.toString()

            fun kept(input: JsonObject?): List<JsonObject> =
                listOfNotNull(input?.takeIf { it == input })
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `ignores a local class with the same name as a tree type`() {
        val code =
            """
            import kotlinx.serialization.json.Json

            class JsonObject(val content: String)

            object JsonNull

            fun buildJsonObject(fill: () -> Unit) =
                fill()

            val own = JsonObject("a").content
            val none = JsonNull
            val built = buildJsonObject { }
            val checked = none is JsonNull
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `reports each tree reader where it is used and skips the import`() {
        val code =
            """
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.boolean
            import kotlinx.serialization.json.booleanOrNull
            import kotlinx.serialization.json.contentOrNull
            import kotlinx.serialization.json.double
            import kotlinx.serialization.json.doubleOrNull
            import kotlinx.serialization.json.float
            import kotlinx.serialization.json.floatOrNull
            import kotlinx.serialization.json.int
            import kotlinx.serialization.json.intOrNull
            import kotlinx.serialization.json.jsonArray
            import kotlinx.serialization.json.jsonNull
            import kotlinx.serialization.json.jsonObject
            import kotlinx.serialization.json.jsonPrimitive
            import kotlinx.serialization.json.long
            import kotlinx.serialization.json.longOrNull

            fun read(element: JsonElement, other: JsonElement?) =
                listOf(
                    element.jsonObject,
                    element.jsonArray,
                    element.jsonNull,
                    other?.jsonPrimitive,
                    element.jsonPrimitive.contentOrNull,
                    element.jsonPrimitive.int,
                    element.jsonPrimitive.intOrNull,
                    element.jsonPrimitive.long,
                    element.jsonPrimitive.longOrNull,
                    element.jsonPrimitive.double,
                    element.jsonPrimitive.doubleOrNull,
                    element.jsonPrimitive.float,
                    element.jsonPrimitive.floatOrNull,
                    element.jsonPrimitive.boolean,
                    element.jsonPrimitive.booleanOrNull,
                )
            """.trimIndent()

        assertThat(
            lines(code)
        ).containsExactly(20, 21, 22, 23, 24, 24, 25, 25, 26, 26, 27, 27, 28, 28, 29, 29, 30, 30, 31, 31, 32, 32, 33, 33, 34, 34).inOrder()
    }

    @Test
    fun `reports reader references and calls on the implicit receiver`() {
        val code =
            """
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.jsonObject
            import kotlinx.serialization.json.jsonPrimitive

            fun objects(elements: List<JsonElement>) =
                elements.map(JsonElement::jsonObject)

            fun JsonElement.primitive() =
                jsonPrimitive
            """.trimIndent()

        assertThat(lines(code)).containsExactly(6, 9).inOrder()
    }

    @Test
    fun `reports aliased reader imports at use sites but ignores local names that match readers`() {
        val renamed =
            """
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.jsonObject as fields

            fun read(element: JsonElement) =
                element.fields
            """.trimIndent()
        val own =
            """
            class Sizes(val int: Int, val long: Long)

            fun JsonObject.int(key: String): Int? =
                null

            fun sizes(sizes: Sizes, section: JsonObject) =
                listOf(sizes.int, sizes.long, section.int("size"))
            """.trimIndent()

        assertThat(listOf(renamed, own).map(::lines)).containsExactly(listOf(5), emptyList<Int>()).inOrder()
    }

    @Test
    fun `wildcard imports flag reader calls on receivers but skip bare names`() {
        val code =
            """
            import kotlinx.serialization.json.*

            fun read(element: JsonElement, int: Int) =
                listOf(element.jsonObject, element.jsonPrimitive.int, int)
            """.trimIndent()

        assertThat(lines(code)).containsExactly(4, 4, 4)
    }

    @Test
    fun `reports type checks, casts and branches on tree types`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonNull
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive

            fun kind(element: JsonElement, any: Any?): String {
                val checked = element is JsonObject
                val refused = element !is JsonArray
                val cast = element as JsonPrimitive
                val safe = any as? JsonObject?
                val full = any as? kotlinx.serialization.json.JsonElement
                return when (element) {
                    is JsonObject -> "object"
                    is JsonArray -> "array"
                    JsonNull -> "null"
                    else -> "primitive"
                }
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(8, 9, 10, 11, 12, 14, 15, 16).inOrder()
    }

    @Test
    fun `ignores casts to types that only contain a tree type`() {
        val code =
            """
            import kotlinx.serialization.json.JsonElement

            fun elements(any: Any?) =
                any as? List<JsonElement>

            fun texts(any: Any?) =
                any is String
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `reports manual node construction and JsonNull as a value but ignores JsonNull as a receiver`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonNull
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive

            val named = JsonObject(mapOf("name" to JsonPrimitive("a")))
            val listed = JsonArray(listOf(named))
            val empty = listOf(JsonObject(emptyMap()))
            val absent = listOf(JsonNull)
            val full = kotlinx.serialization.json.JsonObject(emptyMap())
            val shape = JsonNull.serializer()
            val tree = JsonObject.serializer()
            """.trimIndent()

        assertThat(lines(code)).containsExactly(6, 6, 7, 8, 9, 10).inOrder()
    }

    @Test
    fun `allows null and empty node defaults for parameters and properties but reports nonempty nodes`() {
        val code =
            """
            import kotlinx.serialization.Serializable
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonNull
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive

            @Serializable
            class Row(val kind: JsonElement = JsonNull, val event: JsonObject = JsonObject(emptyMap())) {
                var items: JsonArray = JsonArray(emptyList())
                var text: JsonElement = JsonPrimitive("a")
                var filled: JsonObject = JsonObject(mapOf("a" to kind))
            }

            fun kept(kind: JsonElement = JsonNull) =
                kind
            """.trimIndent()

        assertThat(lines(code)).containsExactly(11, 12).inOrder()
    }

    @Test
    fun `reports builders and calls that fill them`() {
        val code =
            """
            import kotlinx.serialization.json.add
            import kotlinx.serialization.json.addJsonObject
            import kotlinx.serialization.json.buildJsonArray
            import kotlinx.serialization.json.buildJsonObject
            import kotlinx.serialization.json.put
            import kotlinx.serialization.json.putJsonArray

            val built =
                buildJsonObject {
                    put("name", "a")
                    putJsonArray("items") {
                        add(1)
                        addJsonObject { }
                    }
                }
            val list = buildJsonArray { }
            val full = kotlinx.serialization.json.buildJsonObject { }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(9, 10, 11, 12, 13, 16, 17).inOrder()
    }

    @Test
    fun `reports put or add on a receiver only inside a builder`() {
        val code =
            """
            import kotlinx.serialization.json.add
            import kotlinx.serialization.json.buildJsonArray
            import kotlinx.serialization.json.put

            fun fill(map: MutableMap<String, String>, list: MutableList<Int>) {
                map.put("a", "b")
                list.add(1)
            }

            val built =
                buildJsonArray {
                    this.add(1)
                }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(11, 12).inOrder()
    }

    @Test
    fun `wildcard imports flag put or add only inside a builder`() {
        val code =
            """
            import kotlinx.serialization.json.*

            fun fill(list: MutableList<Int>) {
                add(list)
                list.add(1)
            }

            val built =
                buildJsonObject {
                    put("name", "a")
                    putJsonObject("child") { }
                }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(9, 10, 11).inOrder()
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
    fun `reports indexing a parameter, property or receiver declared as a tree`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonObject

            val settings: JsonObject? = null

            class Reader(private val section: JsonObject) {
                fun name() =
                    section["name"]
            }

            fun first(array: JsonArray) =
                array[0]

            fun JsonObject.at(key: String): JsonElement? =
                this[key]

            fun local(): JsonElement? {
                val found: JsonObject = settings ?: return null
                return found["a"]
            }

            fun top() =
                settings?.get("a")
            """.trimIndent()

        assertThat(lines(code)).containsExactly(9, 13, 16, 20, 24).inOrder()
    }

    @Test
    fun `reports indexing an extension property's JSON receiver but allows indexing the class instance`() {
        val code =
            """
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonObject

            val JsonObject.named: JsonElement?
                get() = this["name"]

            class Holder(private val names: Map<String, String>) {
                init {
                    check(this["name"] != null)
                }

                operator fun get(key: String) =
                    names[key]
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(5)
    }

    @Test
    fun `allows JsonNull as a function reference receiver but reports it as a value`() {
        val code =
            """
            import kotlinx.serialization.json.JsonNull

            val shape = JsonNull::serializer
            val absent = listOf(JsonNull)
            """.trimIndent()

        assertThat(lines(code)).containsExactly(4)
    }

    @Test
    fun `reports iteration and collection member access on declared trees`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive

            fun walk(array: JsonArray, section: JsonObject, text: JsonPrimitive) {
                for (element in array) {
                    println(element)
                }
                println(section.keys)
                println(section.entries.size)
                println(section.getValue("a"))
                println(array.map { it.toString() })
                println(text.content)
                println(text.isString)
                section.let { println(it) }
            }
            """.trimIndent()

        assertThat(lines(code)).containsExactly(6, 9, 10, 11, 12, 13, 14).inOrder()
    }

    @Test
    fun `ignores indexing when the name has no declared tree type or a closer declaration shadows it`() {
        val code =
            """
            import kotlinx.serialization.json.JsonObject

            val section: JsonObject? = null

            class Holder(val section: Map<String, String>) {
                fun name() =
                    section["name"]

                fun size() =
                    this.section.keys
            }

            fun name(section: Map<String, String>, other: List<Map<String, String>>) =
                section["name"] + other.map { section -> section["name"] } + other[0].keys

            fun inferred(given: JsonObject): Any? {
                val section = listOf(given)
                return section[0]
            }
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }

    @Test
    fun `skips uses inside a permitted declaration but reports neighboring uses`() {
        val code =
            """
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.jsonPrimitive

            @Suppress("NoRawJson")
            fun name(json: JsonObject) =
                json["name"]?.jsonPrimitive

            fun size(json: JsonObject) =
                json["size"]?.jsonPrimitive
            """.trimIndent()

        assertThat(lines(code)).containsExactly(9, 9)
    }

    @Test
    fun `findings suggest alternatives to reading, building and parsing`() {
        val code =
            """
            import kotlinx.serialization.json.Json
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonNull
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.buildJsonObject
            import kotlinx.serialization.json.jsonObject

            fun read(element: JsonElement) =
                element.jsonObject

            fun cast(element: JsonElement) =
                element as JsonObject

            val built = buildJsonObject { }
            val made = listOf(JsonObject(emptyMap()))
            val none = listOf(JsonNull)
            val parsed = Json.parseToJsonElement("{}")
            """.trimIndent()
        val decode = "Pass the tree along, or decode it into a @Serializable class with decodeFromJsonElement and read that."
        val encode = "Write a @Serializable class and encode it, with encodeToJsonElement where a tree is needed."

        assertThat(findings(code).map { it.message })
            .containsExactly(
                "jsonObject reads into a JSON tree. $decode",
                "A check or cast to JsonObject reads into a JSON tree. $decode",
                "buildJsonObject builds a JSON tree by hand. $encode",
                "JsonObject(...) builds a JSON tree by hand. $encode",
                "JsonNull as a value is a node of a JSON tree, read or built by hand. " +
                    "Leave null to the @Serializable class the tree is decoded into or encoded from.",
                "parseToJsonElement reads text as a tree. " +
                    "Decode the text into a @Serializable class, which may keep a part it does not read as a JsonElement.",
            )
            .inOrder()
    }
}
