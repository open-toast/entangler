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

package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

private val RATED: Map<String, Map<String, Double>> = Json.decodeFromString(RATES)

class UsageTest {
    @Test
    fun `reads Claude Code usage from the result and times shell commands from call to result`() {
        val usage = usage("claude", events(CLAUDE_EVENTS))

        assertThat(usage.tokens).containsExactly("input", 6L, "cached_input", 7L, "cache_write", 11L, "output", 15L).inOrder()
        assertThat(usage.cost).isEqualTo(1.25)
        assertThat(usage.turns).isEqualTo(7)
        assertThat(usage.shells).isEqualTo(2)
        assertThat(usage.gradle).containsExactly(Shell("./gradlew check", 3.25))
    }

    @Test
    fun `times background Claude Code commands until notification`() {
        val events =
            events(
                """
                [[1.0, {"type": "assistant", "message": {"content": [{"type": "tool_use", "name": "Bash", "id": "b", "input": {"command": "./gradlew build", "run_in_background": true}}]}}],
                 [1.5, {"type": "user", "message": {"content": [{"type": "tool_result", "tool_use_id": "b"}]}}],
                 [9.0, {"type": "system", "subtype": "task_notification", "tool_use_id": "b"}]]
                """
            )

        assertThat(usage("claude", events).gradle).containsExactly(Shell("./gradlew build", 8.0))
    }

    @Test
    fun `sums Codex usage across turns, counts cached input separately and reports no cost`() {
        val usage = usage("codex", events(CODEX_EVENTS))

        assertThat(usage.tokens).containsExactly("input", 1100L, "cached_input", 1900L, "cache_write", 0L, "output", 120L).inOrder()
        assertThat(usage.cost).isNull()
        assertThat(usage.turns).isEqualTo(2)
        assertThat(usage.shells).isEqualTo(2)
        assertThat(usage.gradle).containsExactly(Shell("./gradlew :core:test", 2.5))
    }

    @Test
    fun `a session with no events has zero usage`() {
        val usage = usage("claude", emptyList())

        assertThat(usage.tokens.values.toSet()).containsExactly(0L)
        assertThat(usage.turns).isEqualTo(0)
        assertThat(usage.gradle).isEmpty()
    }

    @Test
    fun `prices tokens at the model's rate per million`() {
        val tokens = usage("codex", events(CODEX_EVENTS)).tokens

        assertThat(priced("openai.gpt-6.1-sol", tokens, null, RATED)).isEqualTo(0.00359)
        assertThat(priced("small", tokens, null, RATED)).isEqualTo(0.00011)
    }

    @Test
    fun `keeps reported costs and leaves unrated models unpriced`() {
        val tokens = mapOf("input" to 1000L)

        assertThat(priced("unknown", tokens, null, RATED)).isNull()
        assertThat(priced("unknown", tokens, 0.5, RATED)).isEqualTo(0.5)
        assertThat(priced("openai.gpt-6.1-sol", tokens, 0.5, RATED)).isEqualTo(0.5)
    }
}
