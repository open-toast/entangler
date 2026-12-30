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

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val END = "\u001E\n"

private fun brief(directory: Path): Path =
    listOf(directory.toAbsolutePath(), Path.of("").toAbsolutePath().relativize(directory.toAbsolutePath())).minBy { it.toString().length }

private fun installation(directory: Path, launcher: String = ""): Installation {
    val home = brief(directory)
    listOf("bin", "run", "logs").forEach { home.resolve(it).createDirectories() }
    home.resolve("bin/entangle").also { it.writeText("#!/bin/sh\necho \"$1\" >> \"$0.asked\"\n$launcher\n") }.toFile().setExecutable(true)
    return Installation(home, home.resolve("run/worker.sock"), home.resolve("logs/events.jsonl"), 47912)
}

private fun asked(installation: Installation): List<String> =
    installation.launcher.resolveSibling("entangle.asked").readLines()

private fun answering(socket: Path, reply: String, held: CompletableFuture<Unit>? = null): CompletableFuture<String> {
    val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
    return CompletableFuture.supplyAsync {
        server.use {
            it.accept().use { channel ->
                val request = Channels.newInputStream(channel).readAllBytes().decodeToString()
                val bytes = ByteBuffer.wrap(reply.toByteArray())
                while (bytes.hasRemaining()) {
                    channel.write(bytes)
                }
                held?.get(1, TimeUnit.MINUTES)
                request
            }
        }
    }
}

class WorkerTest {
    @TempDir
    lateinit var temporary: Path

    private fun installation(launcher: String = ""): Installation =
        installation(temporary, launcher)

    @Test
    fun `sends the full request and reads the full reply over the worker socket`() {
        val installation = installation()
        val request = "HOOK claude\n" + "é".repeat(200000)
        val reply = "{\"reason\": \"" + "ü".repeat(200000) + "\"}"
        val received = answering(installation.socket, reply + END)

        assertThat(Worker(installation).ask(request)).isEqualTo(reply)
        assertThat(received.get(1, TimeUnit.MINUTES)).isEqualTo("ASK $request")
    }

    @Test
    fun `returns an empty reply when the worker sends nothing`() {
        val installation = installation()
        val received = answering(installation.socket, END)

        assertThat(Worker(installation).ask("PING")).isEmpty()
        assertThat(received.get(1, TimeUnit.MINUTES)).isEqualTo("ASK PING")
    }

    @Test
    fun `returns the reply at the end marker even if the worker keeps the socket open`() {
        val installation = installation()
        val held = CompletableFuture<Unit>()
        val received = answering(installation.socket, "done\n$END", held)

        val reply = Worker(installation).ask("PING")
        held.complete(Unit)

        assertThat(reply).isEqualTo("done\n")
        assertThat(received.get(1, TimeUnit.MINUTES)).isEqualTo("ASK PING")
    }

    @Test
    fun `throws if the worker disconnects before finishing its reply`() {
        val installation = installation()
        answering(installation.socket, "half")

        assertThrows<IOException> { Worker(installation).ask("PING") }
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
    fun `returns session log objects oldest first and excludes other sessions that mention the id`() {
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

        assertThat(events.map { it.event }).containsExactly("SessionStart", "PreToolUse").inOrder()
        assertThat(Worker(installation).eventsOf("four")).isEmpty()
    }

    @Test
    fun `finds the harness's latest session among events logged since the cutoff`() {
        val installation = installation()
        val lines =
            listOf(
                """{"at": 100, "session": "old", "harness": "devin", "event": "SessionStart"}""",
                """{"at": 200, "session": "one", "harness": "devin", "event": "SessionStart"}""",
                """{"at": 210, "session": "other", "harness": "claude", "event": "SessionStart"}""",
                """{"at": 220, "session": "two", "harness": "devin", "event": "Stop"}""",
                """{"at": 230, "session": "devin", "harness": "claude", "event": "Stop"}""",
            )
        installation.events.writeText(lines.joinToString("\n", postfix = "\n"))
        val worker = Worker(installation)

        assertThat(worker.latest("devin", 150)).isEqualTo("two")
        assertThat(worker.latest("devin", 220)).isEqualTo("two")
        assertThat(worker.latest("devin", 221)).isNull()
        assertThat(worker.latest("agy", 0)).isNull()
        assertThat(Worker(installation(temporary.resolve("bare").createDirectories())).latest("devin", 0)).isNull()
    }

    @Test
    fun `a worker without a log returns no session events`() {
        assertThat(Worker(installation()).eventsOf("one")).isEmpty()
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
    fun `uses a nonempty id as the session id only on session records`() {
        val header = """{"type":"session","version":3,"id":"01a2c325-c195-70ed-bc56-2011dab3e79c","cwd":"/repo"}"""
        val call = """{"type":"tool_execution_start","id":"toolu_1"}"""

        assertThat(sessionOf(objects(sequenceOf(call, header)))).isEqualTo("01a2c325-c195-70ed-bc56-2011dab3e79c")
        assertThat(sessionOf(objects(sequenceOf(call, """{"type":"session","id":""}""")))).isNull()
    }

    @Test
    fun `recognizes sessionID as a session id`() {
        val step = """{"type":"step_start","timestamp":1798575398044,"sessionID":"ses_d3c8d6463ffeNJrccwTB7QmWeF"}"""

        assertThat(sessionOf(objects(sequenceOf(step)))).isEqualTo("ses_d3c8d6463ffeNJrccwTB7QmWeF")
    }
}
