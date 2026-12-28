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

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.number
import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

private const val CONFIG =
    "model_provider = \"corp\"\nmodel = \"gpt\"\nmodel_catalog_json = \"/T/src/model_catalog.json\"\nservice_tier = \"fast\"\n# a comment\n\n" +
        "[model_providers.corp]\nname = \"Corp\"\n# inside\nbase_url = \"https://example.com\"\n\n" +
        "[mcp_servers.entangler]\ncommand = \"/x/bin/entangle-mcp\"\n\n[mcp_servers.other]\ncommand = \"other\"\n\n[hooks.state]\n\n" +
        "[hooks.state.\"/T/src/hooks.json:pre_tool_use:0:0\"]\ntrusted_hash = \"abc\"\n\n" +
        "[hooks.state.\"/elsewhere/hooks.json:stop:0:0\"]\ntrusted_hash = \"def\"\n\n[projects.\"/x\"]\ntrust_level = \"trusted\"\n"
private const val PROVIDERS = "[model_providers.corp]\nname = \"Corp\"\nbase_url = \"https://example.com\"\n\n"
private const val ROOTS = "[\"/home/dev/.gradle\", \"/home/dev/.android\", \"/home/dev/.kotlin\"]"
private val CLAUDE_TAIL =
    listOf("--strict-mcp-config", "--model", "m-1", "--allowedTools", "Bash,Read,Edit,Write,MultiEdit,Glob,Grep", "--output-format") +
        listOf("stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd")

class SessionsTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        Files.createTempDirectory(given.toRealPath(), "evals")

    @Test
    fun `names runs by task, harness, sanitized model, arm and epoch second`() {
        assertThat(runName("rename", "claude", "m/y:2", "on", Instant.ofEpochSecond(NOW))).isEqualTo("rename-claude-m_y_2-on-1766000000")
        assertThat(runName("sync", "codex", "openai.gpt-6.1-sol", "off", Instant.ofEpochSecond(NOW + 1)))
            .isEqualTo("sync-codex-openai.gpt_6.1_sol-off-1766000001")
    }

    @Test
    fun `uses the specified sign-in home or the harness default`() {
        assertThat(source("claude", null, "/home/dev")).isEqualTo("/home/dev/.claude")
        assertThat(source("codex", null, "/home/dev")).isEqualTo("/home/dev/.codex")
        assertThat(source("codex", "~/other", "/home/dev")).isEqualTo("/home/dev/other")
    }

    @Test
    fun `keeps only sign-in and entangler hooks for Claude Code in the on arm`() {
        val expected =
            """{"env": {"A": "1"}, "apiKeyHelper": "helper", "hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "/x/bin/entangle hook claude"}]}], "Stop": [{"hooks": [{"type": "http", "url": "http://127.0.0.1:1/hook/claude"}]}]}}"""

        assertThat(claudeSettings(json(SETTINGS), "on")).isEqualTo(json(expected))
    }

    @Test
    fun `keeps only Claude Code sign-in in the off arm`() {
        assertThat(claudeSettings(json(SETTINGS), "off")).isEqualTo(json("""{"env": {"A": "1"}, "apiKeyHelper": "helper"}"""))
    }

    @Test
    fun `returns no on-arm settings for Claude Code without entangler hooks`() {
        val bare = json("""{"env": {}, "hooks": {"Stop": [{"hooks": [{"type": "command", "command": "say"}]}]}}""")

        assertThat(claudeSettings(bare, "on")).isNull()
        assertThat(claudeSettings(bare, "off")).isEqualTo(json("""{"env": {}}"""))
    }

    @Test
    fun `keeps Codex providers, entangler's server and hook trust in the on arm and updates home paths`() {
        val expected =
            "model_provider = \"corp\"\nmodel_catalog_json = \"/T/xon/model_catalog.json\"\nservice_tier = \"fast\"\n" + PROVIDERS +
                "[mcp_servers.entangler]\ncommand = \"/x/bin/entangle-mcp\"\n\n[hooks.state]\n\n" +
                "[hooks.state.\"/T/xon/hooks.json:pre_tool_use:0:0\"]\ntrusted_hash = \"abc\"\n\n"

        assertThat(codexConfig(CONFIG, "/T/src", "/T/xon", "on")).isEqualTo(expected)
    }

    @Test
    fun `keeps only Codex providers in the off arm`() {
        val expected = "model_provider = \"corp\"\nmodel_catalog_json = \"/T/xoff/model_catalog.json\"\nservice_tier = \"fast\"\n" + PROVIDERS

        assertThat(codexConfig(CONFIG, "/T/src", "/T/xoff", "off")).isEqualTo(expected)
    }

    @Test
    fun `creates a Claude Code home with settings and passes it to the harness`() {
        val directory = temporary()
        directory.file("src/settings.json", SETTINGS)

        val named = harnessHome(directory.resolve("home"), "claude", directory.resolve("src").toString(), "off")

        assertThat(named).isEqualTo("CLAUDE_CONFIG_DIR" to directory.resolve("home").toString())
        assertThat(json(directory.resolve("home/settings.json").readText()).keys).containsExactly("env", "apiKeyHelper")
    }

    @Test
    fun `rejects on-arm Claude Code home setup when the source lacks entangler hooks`() {
        val directory = temporary()
        directory.file("src/settings.json", "{}")

        val refused = assertThrows<PrintMessage> { harnessHome(directory.resolve("home"), "claude", directory.resolve("src").toString(), "on") }

        assertThat(refused).hasMessageThat().isEqualTo("${directory.resolve("src")} has no entangler hooks: install entangler first")
    }

    @Test
    fun `copies Codex sign-in and model catalog in both arms and hooks only in the on arm`() {
        val directory = temporary()
        listOf("auth.json", "model_catalog.json", "hooks.json", "history.jsonl").forEach { directory.file("src/$it", "{}") }
        directory.file("src/config.toml", CONFIG)

        val on = harnessHome(directory.resolve("on"), "codex", directory.resolve("src").toString(), "on")
        harnessHome(directory.resolve("off"), "codex", directory.resolve("src").toString(), "off")

        assertThat(on).isEqualTo("CODEX_HOME" to directory.resolve("on").toString())
        assertThat(
            directory.resolve("on").listDirectoryEntries().map {
                it.name
            }
        ).containsExactly("auth.json", "config.toml", "hooks.json", "model_catalog.json")
        assertThat(
            directory.resolve("off").listDirectoryEntries().map {
                it.name
            }
        ).containsExactly("auth.json", "config.toml", "model_catalog.json")
        assertThat(directory.resolve("on/config.toml").readText()).contains("[mcp_servers.entangler]")
    }

    @Test
    fun `passes Claude Code a goal prompt, tools, output format and cap`() {
        val words = words(Harness("claude", null, true, "15"), "m-1", "Do it.", "/work/repo", "/home/dev", TOOLS, WORKSPACE)

        assertThat(words).containsExactlyElementsIn(listOf("claude", "-p", "/goal Do it.") + CLAUDE_TAIL + "15").inOrder()
    }

    @Test
    fun `passes Claude Code the raw prompt when goals are disabled or the prompt is too long`() {
        val long = "x".repeat(8001)

        assertThat(words(Harness("claude", "claude-alt", false, "2.5"), "m-1", "Do it.", "/work/repo", "/home/dev", TOOLS, WORKSPACE))
            .containsExactlyElementsIn(listOf("claude-alt", "-p", "Do it.") + CLAUDE_TAIL + "2.5")
            .inOrder()
        assertThat(words(Harness("claude", null, true, "40"), "m-1", long, "/work/repo", "/home/dev", TOOLS, WORKSPACE)[2]).isEqualTo(long)
        assertThat(
            words(Harness("claude", null, true, "40"), "m-1", long.drop(1), "/work/repo", "/home/dev", TOOLS, WORKSPACE)[2]
        ).startsWith("/goal x")
    }

    @Test
    fun `gives Codex workspace, network and build tool access before the prompt`() {
        val expected =
            listOf("/opt/codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s", "workspace-write", "-m", "m-1", "-c") +
                listOf(
                    "sandbox_workspace_write.network_access=true",
                    "-c",
                    "sandbox_workspace_write.writable_roots=$ROOTS",
                    "-C",
                    "/work/repo",
                    "Do it."
                )

        assertThat(
            words(Harness("codex", "/opt/codex", true, "15"), "m-1", "Do it.", "/work/repo", "/home/dev", TOOLS, WORKSPACE)
        ).containsExactlyElementsIn(expected).inOrder()
        assertThat(
            words(Harness("codex", null, true, "15"), "m-1", "Do it.", "/work/repo", "/home/dev", TOOLS, WORKSPACE).first()
        ).isEqualTo("codex")
    }

    @Test
    fun `round-trips transcript events with timestamps in seconds to two decimals`() {
        val file = temporary().resolve("transcript.jsonl")
        val events = listOf(Timed(0.126, json("""{"type": "system"}""")), Timed(2.0, json("""{"type": "result", "n": 1}""")))

        writeTranscript(file, events)

        assertThat(
            file.readText()
        ).isEqualTo("{\"at\":0.13,\"event\":{\"type\":\"system\"}}\n{\"at\":2.0,\"event\":{\"type\":\"result\",\"n\":1}}\n")
        assertThat(readTranscript(records(file))).containsExactly(Timed(0.13, events[0].event), events[1]).inOrder()
    }

    @Test
    fun `records session duration, cost, tokens, turns and Gradle runs`() {
        val usage = Usage(mapOf("input" to 6L, "output" to 15L), 1.25, 7, 2, listOf(Shell("./gradlew a", 3.25), Shell("./gradlew b", 1.01)))

        val row = buildJsonObject { measures(12.345, 1.25, usage) }

        assertThat(row).isEqualTo(
            json(
                """{"seconds": 12.3, "cost_usd": 1.25, "tokens": {"input": 6, "output": 15}, "turns": 7, "shell_commands": 2, "gradle_runs": 2, "gradle_seconds": 4.3}"""
            )
        )
        assertThat(
            row.keys
        ).containsExactly("seconds", "cost_usd", "tokens", "turns", "shell_commands", "gradle_runs", "gradle_seconds").inOrder()
    }

    @Test
    fun `records whether the session took a turn and keeps errors only on failure`() {
        assertThat(
            buildJsonObject {
                ending(Ended(emptyList(), 1.0, 3, "boom"), 0)
            }
        ).isEqualTo(json("""{"exit": 3, "errors": "boom", "ran": false}"""))
        assertThat(
            buildJsonObject {
                ending(Ended(emptyList(), 1.0, 0, "noise"), 2)
            }
        ).isEqualTo(json("""{"exit": 0, "errors": "", "ran": true}"""))
    }

    @Test
    fun `counts entangler activity from session events`() {
        val events =
            listOf(
                """{"micros": 1500, "analyses": [{"micros": 2500000, "cached": false}, {"micros": 9, "cached": true}], "told": [{}, {}], "blocked": true}""",
                """{"micros": 2499, "told": []}""",
                """{"analyses": [{"micros": 1234}]}""",
            ).map { LoggedEvent.read(it)!! }
        val expected =
            """{"hooks": 3, "hook_seconds": 0.004, "analyses": 3, "analyses_cached": 1, "analysis_seconds": 2.501, "findings_told": 2, "stops_held": 1}"""

        assertThat(inHooks(events)).isEqualTo(json(expected))
        assertThat(inHooks(emptyList()).number("hooks")).isEqualTo(0.0)
    }
}
