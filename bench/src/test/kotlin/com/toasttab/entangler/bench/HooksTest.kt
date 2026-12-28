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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val CLAUDE_STEPS =
    listOf(
        "Session start",
        "Prompt",
        "Read",
        "Before an edit",
        "After an edit",
        "Before a shell command",
        "After a shell command",
        "Before a shell command that runs Gradle's analyzer tasks",
        "Stop",
        "After a tool call the worker cannot follow",
        "Stop after such a call",
    )
private val COMMON =
    buildJsonObject {
        put("session_id", "bench-1")
        put("cwd", "/checkout")
    }

private fun parsed(text: String): JsonObject =
    Json.parseToJsonElement(text).jsonObject

private class Recording(
    override val reads: Boolean,
    override val everyCall: Boolean,
    private val seen: Path?,
) : Harness {
    val sent = mutableListOf<Pair<String, JsonObject>>()
    val contents = mutableListOf<String?>()
    var failing: String? = null

    override val name = "recording"

    private fun send(kind: String, event: JsonObject): Double {
        check(event.text("hook_event_name") != failing) { "refused" }
        sent += kind to event
        contents += seen?.readText()
        return sent.size.toDouble()
    }

    override fun opening(event: JsonObject): Double =
        send("opening", event)

    override fun prompt(event: JsonObject): Double =
        send("prompt", event)

    override fun tool(event: JsonObject): Double =
        send("tool", event)

    override fun edit(path: String, content: String?): JsonObject =
        buildJsonObject {
            put("tool_name", "Write")
            put("path", path)
            put("content", content)
        }

    override fun close() =
        Unit
}

class HooksTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    @Test
    fun `a Claude Code session reads, edits, runs commands and stops twice`() {
        val steps = steps(Claude(fake().client), "bench-1", "/checkout", "/checkout/A.kt", "edited")

        assertThat(steps.map { it.name }).containsExactlyElementsIn(CLAUDE_STEPS).inOrder()
        assertThat(steps.filterNot { it.paused }.map { it.name }).containsExactly("After an edit")
        assertThat(steps.map { it.event.text("hook_event_name") })
            .containsExactly(
                "SessionStart",
                "UserPromptSubmit",
                "PostToolUse",
                "PreToolUse",
                "PostToolUse",
                "PreToolUse",
                "PostToolUse",
                "PreToolUse",
                "Stop",
                "PostToolUse",
                "Stop",
            ).inOrder()
        assertThat(steps.map { it.event.text("session_id") }.toSet()).containsExactly("bench-1")
        assertThat(steps.map { it.event.text("cwd") }.toSet()).containsExactly("/checkout")
        assertThat(steps[1].event.text("prompt")).isEqualTo("bench")
        assertThat(steps[2].event.child("tool_input").text("file_path")).isEqualTo("/checkout/A.kt")
        assertThat(steps[3].event.text("tool_name")).isEqualTo("Write")
        assertThat(
            steps[4].event.child("tool_input")
        ).containsExactly("file_path", JsonPrimitive("/checkout/A.kt"), "content", JsonPrimitive("edited"))
        assertThat(steps[5].event.child("tool_input").text("command")).isEqualTo("git status --short")
        assertThat(steps[7].event.child("tool_input").text("command")).isEqualTo("./gradlew spotlessCheck detekt")
        assertThat(steps[9].event.text("tool_name")).isEqualTo("Grep")
    }

    @Test
    fun `skips reads and unsupported calls in Codex sessions`() {
        val steps = steps(Codex(fake().client, "/bin/zsh"), "bench-1", "/checkout", "/checkout/A.kt", null)

        assertThat(steps.map { it.name }).containsExactlyElementsIn(CLAUDE_STEPS.take(2) + CLAUDE_STEPS.subList(3, 9)).inOrder()
        assertThat(steps[2].event.text("tool_name")).isEqualTo("apply_patch")
        assertThat(steps[2].event.child("tool_input").text("command"))
            .isEqualTo("*** Begin Patch\n*** Update File: /checkout/A.kt\n@@\n+// bench\n*** End Patch")
    }

    @Test
    fun `runs Claude Code start and prompt via the shell launcher and sends other events over HTTP`() {
        val fake = fake()
        val claude = Claude(fake.client)
        val event = buildJsonObject { put("hook_event_name", "Stop") }

        assertThat(listOf(claude.opening(event), claude.prompt(event), claude.tool(event))).containsExactly(0.0, 0.0, 0.0)
        claude.close()

        val shell = listOf("/bin/sh", "-c", "${fake.home}/bin/entangle hook claude")
        assertThat(fake.ran).containsExactly(shell, shell)
        assertThat(fake.inputs).containsExactly(event.toString(), event.toString())
        assertThat(fake.posted).containsExactly(event.toString())
        assertThat(claude.edit("/A.kt", null).child("tool_input")["content"]).isEqualTo(JsonNull)
    }

    @Test
    fun `fails to start a session if the launcher fails`() {
        val fake = fake()
        fake.runs = { Ran(1, "", "not built") }

        assertThrows<IllegalStateException> { Claude(fake.client).opening(COMMON) }
    }

    @Test
    fun `starts Codex via the launcher in a login shell and sends remaining events via MCP`() {
        val fake = fake()
        val codex = Codex(fake.client, "/bin/zsh")
        val event = JsonObject(COMMON + ("hook_event_name" to JsonPrimitive("Stop")))

        assertThat(listOf(codex.opening(event), codex.prompt(event), codex.tool(event))).containsExactly(0.0, 0.0, 0.0)
        codex.close()

        assertThat(fake.ran).containsExactly(listOf("/bin/zsh", "-lc", "${fake.home}/bin/entangle hook codex"))
        val calls = fake.exchange.sent.map { parsed(it) }
        assertThat(calls.map { it.text("method") }).containsExactly("initialize", "tools/call", "tools/call").inOrder()
        assertThat(calls.map { it.number("id") }).containsExactly(1.0, 2.0, 3.0).inOrder()
        assertThat(calls.map { it.text("jsonrpc") }.toSet()).containsExactly("2.0")
        assertThat(calls[0].child("params").text("protocolVersion")).isEqualTo("2025-03-26")
        assertThat(calls[1].child("params").text("name")).isEqualTo("static_analysis")
        assertThat(calls[1].child("params").child("arguments"))
            .containsExactly("session_id", JsonPrimitive("bench-1"), "cwd", JsonPrimitive("/checkout"), "event", JsonPrimitive("Stop"))
        assertThat(fake.exchange.closed).isTrue()
    }

    @Test
    fun `edits the file just before the post-edit event and restores it afterward`() {
        val fake = fake()
        val file = fake.files("A.kt").resolve("A.kt")
        val harness = Recording(reads = true, everyCall = false, seen = file)

        val played = session(harness, "/checkout", file, Duration.ZERO, FakeTime())

        assertThat(played.id).matches("bench-[0-9a-f]{32}")
        assertThat(played.measured).containsExactlyElementsIn(CLAUDE_STEPS.take(9).mapIndexed { index, name -> name to index + 1.0 }).inOrder()
        assertThat(
            harness.sent.map {
                it.first
            }
        ).containsExactly("opening", "prompt", "tool", "tool", "tool", "tool", "tool", "tool", "tool").inOrder()
        assertThat(harness.contents.take(4).toSet()).containsExactly("// A.kt\n")
        assertThat(harness.contents[4]).matches("// A.kt\n\n// hooks \\d+ [0-9a-f]{8}\n")
        assertThat(harness.sent[3].second.text("content")).isEqualTo(harness.contents[4])
        assertThat(harness.sent.map { it.second.text("session_id") }.toSet()).containsExactly(played.id)
        assertThat(file.readText()).isEqualTo("// A.kt\n")
    }

    @Test
    fun `restores the file even if the session fails`() {
        val fake = fake()
        val file = fake.files("A.kt").resolve("A.kt")
        val harness = Recording(reads = false, everyCall = false, seen = file)
        harness.failing = "Stop"

        assertThrows<IllegalStateException> { session(harness, "/checkout", file, Duration.ZERO, FakeTime()) }

        assertThat(harness.contents.last()).contains("// hooks ")
        assertThat(file.readText()).isEqualTo("// A.kt\n")
    }

    @Test
    fun `uses a nonexistent path and skips edits when no file is given`() {
        val harness = Recording(reads = true, everyCall = true, seen = null)

        val played = session(harness, "/", null, Duration.ZERO, FakeTime())

        assertThat(played.measured).hasSize(11)
        assertThat(harness.sent[3].second.text("path")).isEqualTo("/nowhere/A.kt")
        assertThat(harness.sent[3].second["content"]).isEqualTo(JsonNull)
        assertThat(harness.sent.map { it.second.text("cwd") }.toSet()).containsExactly("/")
    }

    @Test
    fun `pauses before each event except the post-edit event`() {
        val harness = Recording(reads = false, everyCall = false, seen = null)
        val time = FakeTime()

        session(harness, "/", null, Duration.ofMillis(20), time)

        assertThat(harness.sent).hasSize(8)
        assertThat(time.pauses).isEqualTo(List(7) { Duration.ofMillis(20) })
    }

    @Test
    fun `reads worker timings for each session's events in log order`() {
        val fake = fake()
        fake.client.installation.events.writeText(
            """
            {"session":"bench-1","event":"SessionStart","micros":16600}
            {"session":"other","micros":5}
            {"session":"bench-2","micros":300,"note":"after bench-1"}
            {"session":"bench-1","event":"Stop","micros":3600}
            {"session":"bench-3","micros":7}
            {"session":"bench-1","event":"Sto
            """.trimIndent() + "\n"
        )

        assertThat(insideWorker(fake.client.eventsOf, setOf("bench-1", "bench-2", "bench-4")))
            .containsExactly("bench-1", listOf(16.6, 3.6), "bench-2", listOf(0.3))
        assertThat(insideWorker(fake.client.eventsOf, emptySet())).isEmpty()
    }

    @Test
    fun `shows response times and median worker time per event, using 0 for missing log data`() {
        val runs =
            listOf(
                Played("bench-1", listOf("Session start" to 80.0, "Stop" to 6.0)),
                Played("bench-2", listOf("Session start" to 100.0, "Stop" to 8.0)),
                Played("bench-3", listOf("Session start" to 90.0, "Stop" to 7.04)),
            )
        val spent = mapOf("bench-1" to listOf(16.0, 3.0), "bench-2" to listOf(18.0))

        assertThat(hookTable("Hook", "claude", runs, spent))
            .containsExactly(
                "| Hook, claude | Response time (p50 / p90) | Inside the worker (p50) |",
                "|---|---|---|",
                "| Session start | 90.0 / 100.0 ms | 16.0 ms |",
                "| Stop | 7.0 / 8.0 ms | 0.0 ms |",
                "",
            ).inOrder()
    }

    @Test
    fun `skips initial sessions, then measures sessions in the worktree and again without a file`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt")
        val arguments = listOf(worktree.toString(), "--files", fake.home.resolve("files.txt").toString(), "--rounds", "1", "--think-ms", "0")

        val result = Hooks(fake.client).test(arguments)

        val lines = result.stdout.lines()
        assertThat(lines[0]).isEqualTo("| Hook, claude | Response time (p50 / p90) | Inside the worker (p50) |")
        assertThat(lines[13]).isEqualTo("")
        assertThat(lines[14]).isEqualTo("| Hook with nothing to do, claude | Response time (p50 / p90) | Inside the worker (p50) |")
        assertThat(lines.subList(2, 13).map { it.substringAfter("| ").substringBefore(" |") }).containsExactlyElementsIn(CLAUDE_STEPS).inOrder()
        assertThat(lines[2]).matches("\\| Session start \\| \\d+\\.\\d / \\d+\\.\\d ms \\| 0\\.0 ms \\|")
        assertThat(lines).hasSize(29)
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.time.pauses).isEmpty()
        val events = fake.posted.map { parsed(it) }
        assertThat(events).hasSize(5 * 9)
        assertThat(events.map { it.text("cwd") }.distinct()).containsExactly(worktree.toString(), "/").inOrder()
        assertThat(events.mapNotNull { it.child("tool_input").text("file_path") }.distinct())
            .containsExactly("$worktree/A.kt", "$worktree/B.kt", "/nowhere/A.kt")
            .inOrder()
        assertThat(worktree.resolve("A.kt").readText()).isEqualTo("// A.kt\n")
    }

    @Test
    fun `sends Codex events over one connection and closes it afterward`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        val arguments =
            listOf(worktree.toString(), "--files", fake.home.resolve("files.txt").toString(), "--rounds", "1", "--skip", "0", "--think-ms", "0")

        val result = Hooks(fake.client).test(arguments + listOf("--harness", "codex"))

        assertThat(result.stdout).contains("| Hook with nothing to do, codex |")
        assertThat(result.stdout.lines()).hasSize(23)
        assertThat(fake.exchange.sent).hasSize(1 + 3 * 7)
        assertThat(fake.exchange.closed).isTrue()
        assertThat(fake.posted).isEmpty()
    }

    @Test
    fun `skips measurement when worker mode is off`() {
        val fake = fake()
        fake.telling = false

        val result = Hooks(fake.client).test(listOf(fake.files("A.kt").toString(), "--files", fake.home.resolve("files.txt").toString()))

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("mode on")
        assertThat(fake.posted).isEmpty()
    }
}
