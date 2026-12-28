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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private val EVENT: JsonObject =
    Json
        .parseToJsonElement(
            """
            {"event": "PreToolUse", "tool": "Bash", "blocked": false, "took": 0, "note": null, "empty": "", "none": [], "bare": {},
             "tasks": {"asked": ["detekt", 1, "lint"], "verdict": "problems found"}, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}],
             "count": 2, "cost": 0.5, "digits": "7"}
            """
        ).jsonObject

class JsonTest {
    @Test
    fun `keeps only lines that parse as JSON objects`() {
        val lines = sequenceOf("Reading prompt", "[1, 2]", "", """{"type":"result"}""", """{"type":"err""", """{"type":"error"}""")

        assertThat(objects(lines).map { it.text("type") }).containsExactly("result", "error").inOrder()
    }

    @Test
    fun `text returns only string values`() {
        assertThat(EVENT.text("event")).isEqualTo("PreToolUse")
        assertThat(EVENT.text("empty")).isEmpty()
        assertThat(EVENT.text("count")).isNull()
        assertThat(EVENT.text("note")).isNull()
        assertThat(EVENT.text("tasks")).isNull()
        assertThat(EVENT.text("absent")).isNull()
    }

    @Test
    fun `names the missing key when a required string is absent`() {
        assertThat(EVENT.need("tool")).isEqualTo("Bash")
        assertThat(assertThrows<IllegalStateException> { EVENT.need("absent") }).hasMessageThat().contains("\"absent\"")
    }

    @Test
    fun `accepts only numeric values as numbers`() {
        assertThat(EVENT.number("count")).isEqualTo(2.0)
        assertThat(EVENT.number("cost")).isEqualTo(0.5)
        assertThat(listOf("digits", "blocked", "note", "told", "absent").mapNotNull { EVENT.number(it) }).isEmpty()
    }

    @Test
    fun `child returns an object or an empty object if missing`() {
        assertThat(EVENT.child("tasks").text("verdict")).isEqualTo("problems found")
        assertThat(EVENT.child("told")).isEmpty()
        assertThat(EVENT.child("absent")).isEmpty()
    }

    @Test
    fun `items returns array elements or an empty list for non-arrays`() {
        assertThat(EVENT.items("told")).hasSize(2)
        assertThat(EVENT.items("tasks")).isEmpty()
        assertThat(EVENT.items("absent")).isEmpty()
    }

    @Test
    fun `extracts only strings from an array`() {
        assertThat(EVENT.child("tasks").texts("asked")).containsExactly("detekt", "lint").inOrder()
        assertThat(EVENT.texts("absent")).isEmpty()
    }

    @Test
    fun `has rejects null, false, zero and empty values`() {
        assertThat(listOf("event", "tasks", "told", "count").filterNot { EVENT.has(it) }).isEmpty()
        assertThat(listOf("blocked", "took", "note", "empty", "none", "bare", "absent").filter { EVENT.has(it) }).isEmpty()
    }
}
