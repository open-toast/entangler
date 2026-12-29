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

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText

private val LAUNCHER = Path.of("/opt/entangler/bin/entangle")

private const val INSTALLED =
    """{
  "model": "opus",
  "hooks": {
    "SessionStart": [{"hooks": [{"type": "command", "command": "~/.entangler/bin/entangle hook claude", "timeout": 15}]}],
    "PreToolUse": [
      {"matcher": "Bash", "hooks": [{"type": "command", "command": "their-own-check"}]},
      {"matcher": "Edit|Write|MultiEdit|Bash", "hooks": [{"type": "http", "url": "http://127.0.0.1:47912/hook/claude", "timeout": 30}]}
    ],
    "Notification": [{"hooks": [{"type": "command", "command": "their-own-bell"}]}]
  }
}"""

@Suppress("NoRawJson")
private fun settings(text: String): JsonObject =
    Json.parseToJsonElement(text).jsonObject

@Suppress("NoRawJson")
private fun JsonObject.text(key: String): String? =
    get(key)?.jsonPrimitive?.content

class ScriptedTest {
    @Test
    fun `the script writes a failing file, stops and writes the fixed file in separate steps`() {
        val turns = script().fixtures

        assertThat(turns.map { it.scenario.requiredState }).containsExactly("", "written", "stopped", "fixed").inOrder()
        assertThat(turns.map { it.scenario.setState }).containsExactly("written", "stopped", "fixed", "fixed").inOrder()
        assertThat(turns.map { turn -> turn.response.toolCalls?.single()?.arguments?.command })
            .containsExactly(written(Scratch.PROBLEMS), null, written(Scratch.CLEAN), null)
            .inOrder()
        assertThat(written(Scratch.CLEAN)).startsWith("cat > ${Scratch.RELATIVE} <<'")
        assertThat(written(Scratch.CLEAN).lines().drop(1).dropLast(1).joinToString("\n", postfix = "\n")).isEqualTo(Scratch.CLEAN)
    }

    @Test
    fun `writes llmposter fixtures without null fields for turns with no content`() {
        val written = script().text()

        assertThat(
            written
        ).startsWith("""{"fixtures":[{"provider":"anthropic","match":{"tool_schema":"Bash"},"scenario":{"name":"agent-session",""")
        assertThat(written).contains(""""required_state":"written","set_state":"stopped"},"response":{"content":"The file is written."}}""")
        assertThat(written).contains(""""response":{"tool_calls":[{"name":"Bash","arguments":{"command":""")
        assertThat(written).doesNotContain("null")
    }

    @Test
    fun `rejects and stops a model that times out before answering`() {
        val directory = Files.createTempDirectory("scripted")
        val silent = directory.resolve("silent")
        silent.writeText("#!/bin/sh\nexec sleep 600\n")
        silent.toFile().setExecutable(true)
        val times = listOf(Instant.EPOCH, Instant.EPOCH + Duration.ofMinutes(1)).iterator()

        val refused = assertThrows<PrintMessage> { ScriptedModel(silent, directory.resolve("model"), script()) { times.next() } }

        assertThat(refused).hasMessageThat().startsWith("$silent did not answer on http://127.0.0.1:")
    }

    @Test
    fun `each turn answers only Claude Code requests that offer the shell tool`() {
        val turns = script().fixtures

        assertThat(turns.map { it.provider }.distinct()).containsExactly("anthropic")
        assertThat(turns.map { it.match.toolSchema }.distinct()).containsExactly("Bash")
        assertThat(script().text()).doesNotContain("catch_all")
    }

    @Test
    fun `rewrites the file only when the request includes entangler's stop message for that file`() {
        val carried = script().fixtures.map { it.match.bodyJsonpath }

        assertThat(carried.filterNotNull()).hasSize(1)
        assertThat(carried[2]).contains("static-analysis findings from this session")
        assertThat(carried[2]).contains(Scratch.NAME)
    }

    @Test
    fun `the scripted home contains only entangler hooks pointing to the installation under test`() {
        val settings = scriptedSettings(settings(INSTALLED), LAUNCHER, 47_990)!!
        val hooks = settings.getValue("hooks").jsonObject

        assertThat(settings.keys).containsExactly("hooks")
        assertThat(hooks.keys).containsExactly("SessionStart", "PreToolUse")
        val started = hooks.getValue("SessionStart").jsonArray.single().jsonObject.getValue("hooks").jsonArray.single().jsonObject
        val before = hooks.getValue("PreToolUse").jsonArray.single().jsonObject
        assertThat(started.text("command")).isEqualTo("/opt/entangler/bin/entangle hook claude")
        assertThat(started.text("timeout")).isEqualTo("15")
        assertThat(before.text("matcher")).isEqualTo("Edit|Write|MultiEdit|Bash")
        assertThat(before.getValue("hooks").jsonArray.single().jsonObject.text("url")).isEqualTo("http://127.0.0.1:47990/hook/claude")
    }

    @Test
    fun `skips scripted home setup without entangler hooks`() {
        val theirs = settings("""{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "their-own-check"}]}]}}""")

        assertThat(scriptedSettings(theirs, LAUNCHER, 47_990)).isNull()
        assertThat(scriptedSettings(settings("{}"), LAUNCHER, 47_990)).isNull()
    }

    @Test
    fun `scripted sessions use only the scripted model without signing in`() {
        val theirs =
            mapOf(
                "PATH" to "/usr/bin",
                "ANTHROPIC_AUTH_TOKEN" to "theirs",
                "CLAUDE_CODE_USE_BEDROCK" to "1",
                "ANTHROPIC_API_KEY" to "theirs"
            )

        val environment = scriptedEnvironment(theirs, Path.of("/var/home"), "http://127.0.0.1:4000")

        assertThat(environment)
            .containsExactly(
                "PATH",
                "/usr/bin",
                "CLAUDE_CONFIG_DIR",
                "/var/home",
                "ANTHROPIC_BASE_URL",
                "http://127.0.0.1:4000",
                "ANTHROPIC_API_KEY",
                "dummy",
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC",
                "1",
                "CLAUDE_CODE_MAX_RETRIES",
                "0",
            )
    }

    @Test
    fun `reads hooks from the home set in the environment or falls back to the user's home`() {
        assertThat(installedSettings(mapOf("CLAUDE_CONFIG_DIR" to "/elsewhere"), "/home/dev")).isEqualTo(Path.of("/elsewhere/settings.json"))
        assertThat(installedSettings(emptyMap(), "/home/dev")).isEqualTo(Path.of("/home/dev/.claude/settings.json"))
    }
}
