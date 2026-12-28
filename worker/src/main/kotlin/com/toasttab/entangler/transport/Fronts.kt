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

package com.toasttab.entangler.transport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.readJsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal class Fronts(
    harnesses: List<Harness>,
    private val hook: (Event) -> Answer,
    private val admin: (List<String>) -> String,
    private val check: (String, String) -> String,
    private val onError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private val handlers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("front-", 1).factory())
    private val byName = harnesses.associateBy { it.name }

    private val caller = harnesses.firstOrNull { harness -> harness.setup.hooks.any { it.handler is McpTool } }

    val mcpConnections = AtomicInteger()

    @Volatile
    var httpPort: Int? = null
        private set

    @Volatile
    private var closed = false

    @Volatile
    private var unix: ServerSocketChannel? = null

    @Volatile
    private var http: HttpServer? = null

    fun listenUnix(socket: Path) {
        Files.deleteIfExists(socket)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socket))
        unix = server
        Thread.ofVirtual().name("unix-accept").start {
            try {
                while (true) {
                    val channel = server.accept()
                    handlers.execute {
                        try {
                            channel.use { serve(BufferedInputStream(Channels.newInputStream(it)), Channels.newOutputStream(it)) }
                        } catch (failure: Exception) {
                            if (!closed) {
                                onError("unix connection", failure)
                            }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!closed) {
                    throw failure
                }
            }
        }
    }

    override fun close() {
        closed = true
        unix?.close()
        http?.stop(0)
        handlers.shutdownNow()
    }

    fun listenHttp(port: Int) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64)
        val bound = server.address.port
        server.executor = handlers
        server.createContext(HOOK_PATH) { exchange ->
            try {
                val harness = byName[exchange.requestURI.path.removePrefix(HOOK_PATH)]
                if (harness == null || !permitted(exchange, bound)) {
                    exchange.sendResponseHeaders(403, -1)
                    return@createContext
                }
                val payload = parseObject(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val reply = (payload?.let { answer(harness, it) } ?: NOTHING).toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            } finally {
                exchange.close()
            }
        }
        server.start()
        http = server
        httpPort = bound
    }

    private fun permitted(exchange: HttpExchange, port: Int): Boolean =
        exchange.requestMethod == "POST" &&
            exchange.requestHeaders.getFirst("Origin") == null &&
            exchange.requestHeaders.getFirst("Content-Type")?.startsWith("application/json") == true &&
            exchange.requestHeaders.getFirst("Host") in setOf("127.0.0.1:$port", "localhost:$port")

    private fun serve(input: InputStream, output: OutputStream) {
        input.mark(1)
        val first = input.read()
        input.reset()
        if (first == '{'.code) {
            mcpConnections.incrementAndGet()
            try {
                serveMcp(input, output)
            } finally {
                mcpConnections.decrementAndGet()
            }
            return
        }
        val request = readLine(input)
        val ended = request.startsWith(ASK)
        val line = request.removePrefix(ASK)
        val words = line.split(' ').filter { it.isNotEmpty() }
        val reply =
            when (words.firstOrNull()) {
                "HOOK" -> hookLine(line, input)
                "CMD" -> admin(arguments(line))
                "CHECK" -> checkContent(line, input)
                else -> ""
            }
        output.write((if (ended) reply + END else reply).toByteArray())
        output.flush()
    }

    private fun arguments(line: String): List<String> {
        val parts = line.removePrefix("CMD").split('\t')
        return parts.first().split(' ').filter { it.isNotEmpty() } + parts.drop(1)
    }

    private fun serveMcp(input: InputStream, output: OutputStream) {
        while (true) {
            val message = readJsonObject(input)?.let(::parseObject) ?: return
            val id = message["id"] ?: continue
            val result =
                when (message.str("method")) {
                    "initialize" ->
                        buildJsonObject {
                            put("protocolVersion", message.obj("params")?.str("protocolVersion") ?: "2025-03-26")
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") {
                                put("name", "entangler")
                                put("version", "1")
                            }
                        }

                    "ping" -> JsonObject(emptyMap())

                    "tools/list" ->
                        buildJsonObject {
                            putJsonArray("tools") {
                                addJsonObject {
                                    put("name", MCP_TOOL)
                                    put(
                                        "description",
                                        "Receives a hook event and returns the hook's JSON output. Called by hooks, not by the model."
                                    )
                                    putJsonObject("inputSchema") {
                                        put("type", "object")
                                        put("additionalProperties", true)
                                    }
                                }
                            }
                        }

                    "tools/call" -> {
                        val arguments = message.obj("params")?.obj("arguments") ?: JsonObject(emptyMap())
                        val reply = answer(caller, arguments)
                        buildJsonObject {
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "text")
                                    put("text", reply)
                                }
                            }
                            put("isError", false)
                        }
                    }

                    else -> null
                }
            output.write((response(id, result).toString() + "\n").toByteArray())
            output.flush()
        }
    }

    private fun response(id: JsonElement, result: JsonObject?): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            if (result != null) {
                put("result", result)
            } else {
                putJsonObject("error") {
                    put("code", -32601)
                    put("message", "method not found")
                }
            }
        }

    private fun checkContent(line: String, input: InputStream): String {
        val header = line.removePrefix("CHECK").trim()
        val length = header.substringBefore(' ').toIntOrNull() ?: return ""
        return check(header.substringAfter(' '), input.readNBytes(length).toString(Charsets.UTF_8))
    }

    private fun hookLine(line: String, input: InputStream): String {
        val parts = line.removePrefix("HOOK").trimStart().split('\t', limit = 2)
        val harness = byName[parts.firstOrNull()]
        val cwd = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
        val payload = readJsonObject(input)?.let(::parseObject) ?: return NOTHING
        val withCwd = if (cwd != null && "cwd" !in payload) JsonObject(payload + ("cwd" to JsonPrimitive(cwd))) else payload
        return answer(harness, withCwd)
    }

    private fun answer(harness: Harness?, payload: JsonObject): String =
        try {
            harness?.event(payload)?.let { harness.reply(it, hook(it)) } ?: NOTHING
        } catch (failure: Exception) {
            onError("hook", failure)
            NOTHING
        }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) {
                return line.toString(Charsets.UTF_8)
            }
            line.write(byte)
        }
    }
}

internal const val ASK = "ASK "

internal const val END = "\u001E\n"

internal const val MCP_TOOL = "static_analysis"

internal const val HOOK_PATH = "/hook/"
