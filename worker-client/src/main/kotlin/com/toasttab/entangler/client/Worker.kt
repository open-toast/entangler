package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.PrintMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import kotlin.io.path.exists
import kotlin.io.path.useLines

/** A client for the worker in [installation] that uses its socket and launcher. */
class Worker(
    private val installation: Installation
) {
    fun ask(request: String): String =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(installation.socket))
            val bytes = ByteBuffer.wrap(request.toByteArray())
            while (bytes.hasRemaining()) {
                channel.write(bytes)
            }
            channel.shutdownOutput()
            Channels.newInputStream(channel).readAllBytes().decodeToString()
        }

    /** Runs the launcher with [words] as arguments and returns its output even if it exits with an error. */
    fun launcher(vararg words: String): String =
        run(listOf(installation.launcher.toString(), *words)).output

    /** Starts the worker if it isn't running. Throws if startup fails. */
    fun start() {
        val status = ProcessBuilder(installation.launcher.toString(), "start").inheritIO().start().waitFor()
        check(status == 0) { "${installation.launcher} start ended with $status" }
    }

    /** Starts the worker if it isn't running and exits the program if the worker isn't configured to report findings to agents. */
    fun requireTelling() {
        start()
        val mode = launcher("mode").trim()
        if ("ON" !in mode.uppercase()) {
            throw PrintMessage("the worker's mode is '$mode': run `bin/entangle mode on` first", statusCode = 1, printError = true)
        }
    }

    /** Returns the worker's log events for [session], oldest first, or an empty list if the log is missing. */
    fun eventsOf(session: String): List<JsonObject> =
        if (installation.events.exists()) installation.events.useLines { lines -> objects(lines.filter { session in it }) } else emptyList()
}

/** Parses one JSON object per line in [lines], skipping lines that contain anything else. */
fun objects(lines: Sequence<String>): List<JsonObject> =
    lines.mapNotNull { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }.toList()

/** Returns the first session ID in the harness output [events], or null if no event specifies one. */
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event -> SESSION_KEYS.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } } }

/** Returns the string at [key], or null if none is present. */
fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Returns the object at [key], or an empty object if none is present. */
fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }

private val SESSION_KEYS = listOf("session_id", "thread_id")
