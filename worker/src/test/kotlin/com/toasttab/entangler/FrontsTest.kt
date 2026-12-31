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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.transport.ACCEPT_PAUSE
import com.toasttab.entangler.transport.END
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.transport.MCP_TOOL
import com.toasttab.entangler.transport.McpRequest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

private const val EVENT = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ANSWER = """{"decision":"block","reason":"r"}"""
private const val JSON = "Content-Type: application/json"
private const val DONE = "done\n"
private const val TIMINGS = """{"planMicros":1}"""
private const val MULTIBYTE = "val greeting = \"héllo ✓\"\n"

private fun ask(socket: Path, request: String): String =
    SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { channel ->
        channel.write(ByteBuffer.wrap(request.toByteArray()))
        Channels.newInputStream(channel).readAllBytes().toString(Charsets.UTF_8)
    }

private class McpConnection(
    socket: Path
) : AutoCloseable {
    private val channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))
    private val replies = Channels.newInputStream(channel).bufferedReader()

    fun tell(message: String) {
        channel.write(ByteBuffer.wrap("$message\n".toByteArray()))
    }

    fun call(message: String): JsonObject {
        tell(message)
        return parseObject(replies.readLine())!!
    }

    override fun close() {
        channel.close()
    }
}

private fun JsonObject.results(key: String, field: String): List<String?>? =
    obj("result")?.list(key)?.map { (it as JsonObject).str(field) }

private class Stand(
    override val name: String,
    calls: Boolean
) : Harness {
    override val title = name
    override val setup = Setup("", "", false, listOfNotNull(Hook(Moment.STOP, null, McpTool(1)).takeIf { calls }), null, "")

    override fun event(payload: HookPayload): Event? =
        payload.sessionId?.let {
            Event(
                this, Moment.STOP, it, null,
                payload.cwd?.let(
                    Path::of
                ),
                null, null, emptyList(), null, false, null, emptyList(), null, payload.agentId
            ) {
                null
            }
        }

    override fun reply(event: Event, answer: Answer): String =
        answer.hold ?: NOTHING
}

private val HARNESSES = listOf(Stand("poster", false), Stand("caller", true))

@Timeout(60)
class FrontsTest {
    private val events = CopyOnWriteArrayList<Event>()
    private val commands = CopyOnWriteArrayList<List<String>>()
    private val checks = CopyOnWriteArrayList<Pair<String, String>>()
    private val connections = AtomicInteger()
    private val fronts =
        Fronts(
            harnesses = HARNESSES,
            hook = {
                events += it
                Answer(hold = ANSWER)
            },
            admin = {
                commands += it
                DONE
            },
            check = { path, content ->
                checks += path to content
                TIMINGS
            },
            connections = { connections.incrementAndGet() },
            onError = { _, failure -> throw failure },
        )
    private val directories = mutableListOf<Path>()
    private val port by lazy { fronts.also { it.listenHttp(0) }.httpPort!! }
    private val socket by lazy { socketPath().also { fronts.listenUnix(it, Never) } }

    /** Use `/tmp` because a path under the test's temporary directory can be too long for a Unix socket address. */
    private fun socketPath(): Path =
        Files.createTempDirectory(Path.of("/tmp"), "fronts").also { directories.add(it) }.resolve("s")

    @AfterEach
    fun remove() {
        fronts.close()
        directories.forEach { it.toFile().deleteRecursively() }
    }

    private fun handled(): List<String> =
        events.map { "${it.harness.name} ${it.session}" }

    private fun post(path: String, vararg headers: String): String =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val head = (listOf("POST $path HTTP/1.1", "Content-Length: ${EVENT.length}", "Connection: close") + headers).joinToString("\r\n")
            socket.getOutputStream().write("$head\r\n\r\n$EVENT".toByteArray())
            socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
        }

    @Test
    fun `logs a failed command, sends an empty reply and handles the next command`() {
        val failures = LinkedBlockingQueue<String>()
        val asked = AtomicInteger()
        val admin = { _: List<String> -> if (asked.getAndIncrement() == 0) error("broken") else DONE }
        val reported = { what: String, failure: Throwable -> failures.put("$what: ${failure.message}") }

        Fronts(HARNESSES, { Answer() }, admin, { _, _ -> TIMINGS }, {}, reported).use { failing ->
            val listening = socketPath().also { failing.listenUnix(it, Never) }

            assertThat(ask(listening, "CMD status\n")).isEmpty()
            assertThat(failures.take()).isEqualTo("unix connection: broken")
            assertThat(ask(listening, "CMD status\n")).isEqualTo(DONE)
        }
        assertThat(failures).isEmpty()
    }

    @Test
    fun `logs accept failures, waits before retrying and counts consecutive failures on success`() {
        val failures = LinkedBlockingQueue<String>()
        val pauses = LinkedBlockingQueue<Pair<Duration, () -> Unit>>()
        val refused = AtomicInteger(3)
        val listening = socketPath()
        val reported = { what: String, failure: Throwable -> failures.put("$what: ${failure.message}") }

        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(listening))
            Fronts(HARNESSES, { Answer() }, { DONE }, { _, _ -> TIMINGS }, {}, reported).use { failing ->
                val pausing =
                    Deadlines { delay, task ->
                        pauses.put(delay to task)
                        Deadline {}
                    }
                failing.accepting(pausing) {
                    if (refused.getAndDecrement() > 0) {
                        throw IOException("Too many open files")
                    }
                    server.accept()
                }
                val paused = List(3) { pauses.take().also { (_, resume) -> resume() }.first }
                val answered = ask(listening, "CMD status\n")

                assertThat(paused).containsExactly(ACCEPT_PAUSE, ACCEPT_PAUSE, ACCEPT_PAUSE)
                assertThat(answered).isEqualTo(DONE)
                assertThat(failures.take()).isEqualTo("unix accept, tried again every 100 ms: Too many open files")
                assertThat(failures.take())
                    .isEqualTo("unix accept, 3 times in a row before a connection was accepted, the first time: Too many open files")
                assertThat(ask(listening, "CMD status\n")).isEqualTo(DONE)
                assertThat(failures).isEmpty()
                assertThat(pauses).isEmpty()
            }
        }
    }

    @Test
    fun `exposes the port only after binding succeeds`() {
        assertThat(fronts.httpPort).isNull()
        val listened = port
        assertThat(fronts.httpPort).isEqualTo(listened)
        Fronts(HARNESSES, { Answer() }, { DONE }, { _, _ -> TIMINGS }, {}) { _, failure -> throw failure }.use { second ->
            assertThrows<BindException> { second.listenHttp(port) }
            assertThat(second.httpPort).isNull()
        }
    }

    @Test
    fun `appends the end line only to replies to ASK requests`() {
        val requests = listOf("CMD status\n", "HOOK poster\n$EVENT", "HOOK nobody\n$EVENT", "CHECK 1 /a/B.kt\nx")

        val asked = requests.map { ask(socket, "ASK $it") }
        val plain = requests.take(2).map { ask(socket, it) }

        assertThat(asked).containsExactly(DONE + END, ANSWER + END, NOTHING + END, TIMINGS + END).inOrder()
        assertThat(plain).containsExactly(DONE, ANSWER).inOrder()
        assertThat(commands).containsExactly(listOf("status"), listOf("status"))
    }

    @Test
    fun `handles a harness POST and returns the response`() {
        val reply = post("/hook/poster", "Host: 127.0.0.1:$port", JSON)

        assertThat(reply).startsWith("HTTP/1.1 200")
        assertThat(reply).endsWith(ANSWER)
        assertThat(reply.lowercase()).contains("content-type: application/json")
        assertThat(handled()).containsExactly("poster s")
    }

    @Test
    fun `rejects requests a web page could send`() {
        val refused =
            listOf(
                post("/hook/poster", "Host: 127.0.0.1:$port", JSON, "Origin: https://example.com"),
                post("/hook/poster", "Host: 127.0.0.1:$port", "Content-Type: text/plain"),
                post("/hook/poster", "Host: example.com:$port", JSON),
            )

        refused.forEach { assertThat(it).startsWith("HTTP/1.1 403") }
        assertThat(events).isEmpty()
    }

    @Test
    fun `rejects hook paths with an unknown harness or extra path segments`() {
        assertThat(post("/hook/poster/0123abcd", "Host: 127.0.0.1:$port", JSON)).startsWith("HTTP/1.1 403")
        assertThat(post("/hook/nobody", "Host: 127.0.0.1:$port", JSON)).startsWith("HTTP/1.1 403")
        assertThat(events).isEmpty()
    }

    @Test
    fun `routes a socket event to the harness named on its header line`() {
        assertThat(ask(socket, "HOOK caller\n$EVENT")).isEqualTo(ANSWER)
        assertThat(handled()).containsExactly("caller s")
    }

    @Test
    fun `socket hook uses a nonempty fallback directory only when the payload omits cwd`() {
        assertThat(ask(socket, "HOOK caller\t/a b/repo\n$EVENT")).isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\t/ignored\n" + """{"hook_event_name":"Stop","session_id":"s","cwd":"/from/payload"}"""))
            .isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\t\n$EVENT")).isEqualTo(ANSWER)
        assertThat(events.map { it.cwd }).containsExactly(Path.of("/a b/repo"), Path.of("/from/payload"), null).inOrder()
    }

    @Test
    fun `silently skips duplicate marks for the same caller and handles new marks and unmarked events`() {
        val marked = """{"hook_event_name":"Stop","session_id":"s","agent_id":"m1"}"""
        val other = """{"hook_event_name":"Stop","session_id":"s","agent_id":"m2"}"""

        assertThat(ask(socket, "HOOK caller\n$marked")).isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\n$marked")).isEqualTo(NOTHING)
        assertThat(ask(socket, "HOOK poster\n$marked")).isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\n$other")).isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\n$EVENT")).isEqualTo(ANSWER)
        assertThat(ask(socket, "HOOK caller\n$EVENT")).isEqualTo(ANSWER)
        assertThat(handled()).containsExactly("caller s", "poster s", "caller s", "caller s", "caller s").inOrder()
    }

    @Test
    fun `returns an empty reply if the harness is missing or unknown`() {
        assertThat(ask(socket, "HOOK nobody\n$EVENT")).isEqualTo(NOTHING)
        assertThat(ask(socket, "HOOK\n$EVENT")).isEqualTo(NOTHING)
        assertThat(events).isEmpty()
    }

    @Test
    fun `returns an empty reply for events the harness ignores`() {
        assertThat(ask(socket, "HOOK poster\n{}")).isEqualTo(NOTHING)
        assertThat(events).isEmpty()
    }

    @Test
    fun `passes socket commands to the worker as separate arguments`() {
        assertThat(ask(socket, "CMD mode  off\n")).isEqualTo(DONE)
        assertThat(commands).containsExactly(listOf("mode", "off"))
    }

    @Test
    fun `sends no reply for a socket line that is not a hook, command or check`() {
        assertThat(ask(socket, "DANCE now\n")).isEqualTo("")
        assertThat(commands).isEmpty()
        assertThat(handled()).isEmpty()
    }

    @Test
    fun `splits arguments on tabs after the first tab to preserve spaces`() {
        ask(socket, "CMD check\t/a b/One.kt\t/c/Two.kt\n")

        assertThat(commands).containsExactly(listOf("check", "/a b/One.kt", "/c/Two.kt"))
    }

    @Test
    fun `reads check input by byte count even when the path contains a space`() {
        val reply = ask(socket, "CHECK ${MULTIBYTE.toByteArray().size} /a b/Greeting.kt\n$MULTIBYTE")

        assertThat(reply).isEqualTo(TIMINGS)
        assertThat(checks).containsExactly("/a b/Greeting.kt" to MULTIBYTE)
    }

    @Test
    fun `returns an empty reply when a hook fails`() {
        val failures = CopyOnWriteArrayList<String>()
        Fronts(HARNESSES, { error("broken") }, { "" }, { _, _ -> "" }, {}) { what, _ -> failures += what }.use { failing ->
            assertThat(ask(socketPath().also { failing.listenUnix(it, Never) }, "HOOK poster\n$EVENT")).isEqualTo(NOTHING)
        }

        assertThat(failures).containsExactly("hook")
    }

    @Test
    fun `retries a marked event on redelivery if handling failed`() {
        val marked = """{"hook_event_name":"Stop","session_id":"s","agent_id":"m1"}"""
        val tries = AtomicInteger()
        val hook = { _: Event -> if (tries.incrementAndGet() == 1) error("broken") else Answer(hold = ANSWER) }
        Fronts(HARNESSES, hook, { "" }, { _, _ -> "" }, {}) { _, _ -> }.use { failing ->
            val listening = socketPath().also { failing.listenUnix(it, Never) }

            val first = ask(listening, "HOOK caller\n$marked")
            val again = ask(listening, "HOOK caller\n$marked")

            assertThat(first).isEqualTo(NOTHING)
            assertThat(again).isEqualTo(ANSWER)
            assertThat(ask(listening, "HOOK caller\n$marked")).isEqualTo(NOTHING)
        }
    }

    @Test
    fun `offers one MCP tool and routes calls to the harness whose hooks use it`() {
        McpConnection(socket).use { client ->
            val initialized = client.call("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}""")
            client.tell("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            val listed = client.call("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
            val called = client.call("""{"jsonrpc":"2.0","id":"three","method":"tools/call","params":{"name":"$MCP_TOOL","arguments":$EVENT}}""")

            assertThat(initialized.obj("result")?.str("protocolVersion")).isEqualTo("2024-11-05")
            assertThat(listed.int("id")).isEqualTo(2)
            assertThat(listed.results("tools", "name")).containsExactly(MCP_TOOL)
            assertThat(called.str("id")).isEqualTo("three")
            assertThat(called.results("content", "text")).containsExactly(ANSWER)
            assertThat(handled()).containsExactly("caller s")
        }
    }

    @Test
    fun `returns an error for an unsupported method`() {
        McpConnection(socket).use { client ->
            val reply = client.call("""{"jsonrpc":"2.0","id":7,"method":"resources/list"}""")

            assertThat(reply.obj("error")?.int("code")).isEqualTo(-32601)
            assertThat(reply.keys).doesNotContain("result")
        }
    }

    @Test
    fun `handles messages and events with mistyped fields without acting on them`() {
        McpConnection(socket).use { client ->
            val odd = client.call("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":["a"]}""")
            val called = client.call("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"arguments":{"session_id":["s"]}}}""")

            assertThat(odd.obj("error")?.str("message")).isEqualTo("method not found")
            assertThat(called.results("content", "text")).containsExactly(NOTHING)
        }
        assertThat(ask(socket, "HOOK caller\n" + """{"hook_event_name":"Stop","session_id":7,"cwd":["/a"]}""")).isEqualTo(NOTHING)
        assertThat(McpRequest.read("""["no", "object"]""")).isNull()
        assertThat(handled()).isEmpty()
    }

    @Test
    fun `counts an MCP connection only while it is open`() {
        McpConnection(socket).use { client ->
            client.call("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")

            assertThat(fronts.mcpConnections.get()).isEqualTo(1)
            assertThat(connections.get()).isEqualTo(1)
        }

        await { fronts.mcpConnections.get() == 0 && connections.get() == 2 }
    }
}
