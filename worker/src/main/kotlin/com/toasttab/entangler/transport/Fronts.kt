package com.toasttab.entangler.transport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.readJsonObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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
    private val hook: (HookEvent) -> String,
    private val admin: (List<String>) -> String,
    private val check: (String, String) -> String,
    private val onError: (String, Throwable) -> Unit,
) {
    private val handlers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("front-", 1).factory())

    val mcpConnections = AtomicInteger()

    @Volatile
    var httpPort: Int? = null
        private set

    fun listenUnix(socket: Path) {
        Files.deleteIfExists(socket)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socket))
        Thread.ofVirtual().name("unix-accept").start {
            while (true) {
                val channel = server.accept()
                handlers.execute {
                    try {
                        channel.use { serve(BufferedInputStream(Channels.newInputStream(it)), Channels.newOutputStream(it)) }
                    } catch (failure: Exception) {
                        onError("unix connection", failure)
                    }
                }
            }
        }
    }

    fun listenHttp(port: Int): Int {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64)
        val bound = server.address.port
        server.executor = handlers
        server.createContext("/hook/") { exchange ->
            try {
                val parts = exchange.requestURI.path.split('/')
                if (!permitted(exchange, parts, bound)) {
                    exchange.sendResponseHeaders(403, -1)
                    return@createContext
                }
                val payload = parseObject(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val reply = (payload?.let { answer(parts[2], it) } ?: "{}").toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            } finally {
                exchange.close()
            }
        }
        server.start()
        httpPort = bound
        return bound
    }

    private fun permitted(exchange: HttpExchange, parts: List<String>, port: Int): Boolean =
        exchange.requestMethod == "POST" &&
            parts.size == 3 &&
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
        val line = readLine(input)
        val words = line.split(' ').filter { it.isNotEmpty() }
        val reply =
            when (words.firstOrNull()) {
                "HOOK" -> readJsonObject(input)?.let(::parseObject)?.let { answer(words.getOrElse(1) { "claude" }, it) } ?: "{}"
                "CMD" -> admin(arguments(line))
                "CHECK" -> checkContent(line, input)
                else -> ""
            }
        output.write(reply.toByteArray())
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
                        val reply = answer("codex", arguments)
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
                    put("data", JsonNull)
                }
            }
        }

    private fun checkContent(line: String, input: InputStream): String {
        val header = line.removePrefix("CHECK").trim()
        val length = header.substringBefore(' ').toIntOrNull() ?: return ""
        return check(header.substringAfter(' '), input.readNBytes(length).toString(Charsets.UTF_8))
    }

    private fun answer(harness: String, payload: JsonObject): String =
        try {
            hook(HookEvent.parse(harness, payload))
        } catch (failure: Exception) {
            onError("hook", failure)
            "{}"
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

internal const val MCP_TOOL = "static_analysis"
