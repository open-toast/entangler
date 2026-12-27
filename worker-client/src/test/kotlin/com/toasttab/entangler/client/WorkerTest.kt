package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private val EVENT: JsonObject =
    Json
        .parseToJsonElement(
            """
            {"event": "PreToolUse", "tool": "Bash", "blocked": false, "took": 0, "note": null, "empty": "", "none": [], "bare": {},
             "tasks": {"asked": ["detekt"], "verdict": "problems found"}, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}], "count": 2}
            """
        ).jsonObject

private fun brief(directory: Path): Path =
    listOf(directory.toAbsolutePath(), Path.of("").toAbsolutePath().relativize(directory.toAbsolutePath())).minBy { it.toString().length }

private fun installation(launcher: String = ""): Installation {
    val home = brief(Files.createTempDirectory("w"))
    listOf("bin", "var/run", "var/log").forEach { home.resolve(it).createDirectories() }
    home.resolve("bin/entangle").also { it.writeText("#!/bin/sh\necho \"$1\" >> \"$0.asked\"\n$launcher\n") }.toFile().setExecutable(true)
    return Installation(home)
}

private fun asked(installation: Installation): List<String> =
    installation.launcher.resolveSibling("entangle.asked").readLines()

private fun answering(socket: Path, reply: String): CompletableFuture<String> {
    val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
    return CompletableFuture.supplyAsync {
        server.use {
            it.accept().use { channel ->
                val request = Channels.newInputStream(channel).readAllBytes().decodeToString()
                val bytes = ByteBuffer.wrap(reply.toByteArray())
                while (bytes.hasRemaining()) {
                    channel.write(bytes)
                }
                request
            }
        }
    }
}

class WorkerTest {
    @Test
    fun `sends the full request and reads the full reply over the worker socket`() {
        val installation = installation()
        val request = "HOOK claude\n" + "é".repeat(200000)
        val reply = "{\"reason\": \"" + "ü".repeat(200000) + "\"}"
        val received = answering(installation.socket, reply)

        assertThat(Worker(installation).ask(request)).isEqualTo(reply)
        assertThat(received.get(1, TimeUnit.MINUTES)).isEqualTo(request)
    }

    @Test
    fun `returns an empty reply when the worker sends nothing`() {
        val installation = installation()
        val received = answering(installation.socket, "")

        assertThat(Worker(installation).ask("PING")).isEmpty()
        assertThat(received.get(1, TimeUnit.MINUTES)).isEqualTo("PING")
    }

    @Test
    fun `throws if the worker is not listening`() {
        assertThrows<IOException> { Worker(installation()).ask("PING") }
    }

    @Test
    fun `passes arguments to the launcher and returns its output even on failure`() {
        val installation = installation("printf '%s|' \"$@\"; echo errors >&2; exit 3")

        assertThat(Worker(installation).launcher("check", "a file.kt", "b.kt")).isEqualTo("check|a file.kt|b.kt|")
    }

    @Test
    fun `asks the launcher to start the worker`() {
        val installation = installation()

        Worker(installation).start()

        assertThat(asked(installation)).containsExactly("start")
    }

    @Test
    fun `reports the launcher and exit status if worker startup fails`() {
        val installation = installation("exit 7")

        val thrown = assertThrows<IllegalStateException> { Worker(installation).start() }

        assertThat(thrown).hasMessageThat().isEqualTo("${installation.launcher} start ended with 7")
    }

    @Test
    fun `starts the worker before checking that mode is on`() {
        val installation = installation("if [ \"$1\" = mode ]; then echo 'mode: on'; fi")

        Worker(installation).requireTelling()

        assertThat(asked(installation)).containsExactly("start", "mode").inOrder()
    }

    @Test
    fun `exits with instructions to enable the worker if mode is off`() {
        val installation = installation("if [ \"$1\" = mode ]; then echo ' off '; fi")

        val thrown = assertThrows<PrintMessage> { Worker(installation).requireTelling() }

        assertThat(thrown).hasMessageThat().isEqualTo("the worker's mode is 'off': run `bin/entangle mode on` first")
        assertThat(thrown.statusCode).isEqualTo(1)
        assertThat(thrown.printError).isTrue()
    }

    @Test
    fun `skips the mode check if worker startup fails`() {
        val installation = installation("exit 1")

        assertThrows<IllegalStateException> { Worker(installation).requireTelling() }
        assertThat(asked(installation)).containsExactly("start")
    }

    @Test
    fun `returns only the session's logged events in chronological order`() {
        val installation = installation()
        val lines =
            listOf(
                """{"session": "one", "event": "SessionStart"}""",
                """{"session": "two", "event": "SessionStart"}""",
                """{"session": "one", "event": "PreToolUse", "tool": "Bash"}""",
                """{"session": "one", "event": "PostToo""",
                """["one"]""",
                "",
                """{"session": "three", "note": "after one"}""",
            )
        installation.events.writeText(lines.joinToString("\n", postfix = "\n"))

        val events = Worker(installation).eventsOf("one")

        assertThat(events.map { it.text("session") to (it.text("event") ?: it.text("note")) })
            .containsExactly("one" to "SessionStart", "one" to "PreToolUse", "three" to "after one")
            .inOrder()
        assertThat(Worker(installation).eventsOf("four")).isEmpty()
    }

    @Test
    fun `a worker without a log returns no session events`() {
        assertThat(Worker(installation()).eventsOf("one")).isEmpty()
    }

    @Test
    fun `keeps only lines that parse as JSON objects`() {
        val lines = sequenceOf("Reading prompt", "[1, 2]", "", """{"type":"result"}""", """{"type":"err""", """{"type":"error"}""")

        assertThat(objects(lines).map { it.text("type") }).containsExactly("result", "error").inOrder()
    }

    @Test
    fun `uses the first nonempty session or thread id in the events`() {
        val events =
            objects(
                sequenceOf(
                    """{"type":"x"}""",
                    """{"session_id":""}""",
                    """{"session_id":"","thread_id":"thread"}""",
                    """{"session_id":"later"}"""
                )
            )

        assertThat(sessionOf(events)).isEqualTo("thread")
        assertThat(sessionOf(events.take(2))).isNull()
        assertThat(sessionOf(emptyList())).isNull()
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
    fun `has rejects null, false, zero and empty values`() {
        assertThat(listOf("event", "tasks", "told", "count").filterNot { EVENT.has(it) }).isEmpty()
        assertThat(listOf("blocked", "took", "note", "empty", "none", "bare", "absent").filter { EVENT.has(it) }).isEmpty()
    }
}
