package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.transport.Fronts
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

private const val EVENT = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ANSWER = """{"decision":"block","reason":"r"}"""
private const val JSON = "Content-Type: application/json"

class FrontsTest {
    private val events = CopyOnWriteArrayList<HookEvent>()
    private val fronts =
        Fronts(
            hook = {
                events += it
                ANSWER
            },
            admin = { "" },
            check = { _, _ -> "" },
            onError = { _, failure -> throw failure },
        )
    private val port = fronts.listenHttp(0)

    private fun post(path: String, vararg headers: String): String =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val head = (listOf("POST $path HTTP/1.1", "Content-Length: ${EVENT.length}", "Connection: close") + headers).joinToString("\r\n")
            socket.getOutputStream().write("$head\r\n\r\n$EVENT".toByteArray())
            socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
        }

    @Test
    fun `handles a harness POST and returns the response`() {
        val reply = post("/hook/claude", "Host: 127.0.0.1:$port", JSON)

        assertThat(reply).startsWith("HTTP/1.1 200")
        assertThat(reply).endsWith(ANSWER)
        assertThat(events.map { "${it.harness} ${it.name} ${it.session}" }).containsExactly("claude Stop s")
    }

    @Test
    fun `rejects requests a web page could send`() {
        val refused =
            listOf(
                post("/hook/claude", "Host: 127.0.0.1:$port", JSON, "Origin: https://example.com"),
                post("/hook/claude", "Host: 127.0.0.1:$port", "Content-Type: text/plain"),
                post("/hook/claude", "Host: example.com:$port", JSON),
            )

        refused.forEach { assertThat(it).startsWith("HTTP/1.1 403") }
        assertThat(events).isEmpty()
    }

    @Test
    fun `rejects extra path segments after the harness name`() {
        assertThat(post("/hook/claude/0123abcd", "Host: 127.0.0.1:$port", JSON)).startsWith("HTTP/1.1 403")
        assertThat(events).isEmpty()
    }
}
