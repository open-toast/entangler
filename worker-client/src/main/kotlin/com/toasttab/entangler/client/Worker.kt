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

import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import kotlin.io.path.exists
import kotlin.io.path.useLines

/** A client for the worker in [installation] that uses its socket and launcher. */
class Worker(
    private val installation: Installation
) {
    /**
     * Sends [request] over the worker's socket and reads only through the reply's end marker. Returns the reply or throws
     * if the connection closes before the marker arrives.
     */
    fun ask(request: String): String =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(installation.socket))
            Channels.newOutputStream(channel).write("$ASK$request".toByteArray())
            channel.shutdownOutput()
            val input = Channels.newInputStream(channel).buffered()
            val reply = ByteArrayOutputStream()
            var last = -1
            while (true) {
                val byte = input.read()
                if (byte < 0) {
                    throw IOException("the worker went away before it answered")
                }
                if (last == SEPARATOR && byte == '\n'.code) {
                    break
                }
                if (last >= 0) {
                    reply.write(last)
                }
                last = byte
            }
            reply.toString(Charsets.UTF_8)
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
            throw refusal("the worker's mode is '$mode': run `bin/entangle mode on` first")
        }
    }

    /**
     * Returns the session ID for the last event the worker logged for [harness] at or after [since] (milliseconds since
     * the epoch), or null if none matched. Use this when the harness doesn't print a session ID.
     */
    fun latest(harness: String, since: Long): String? {
        if (!installation.events.exists()) {
            return null
        }
        return installation.events.useLines { lines ->
            lines
                .filter { harness in it }
                .mapNotNull(LoggedEvent::read)
                .lastOrNull { it.harness == harness && it.at >= since }
                ?.session
        }
    }

    /** Returns the worker's events for [session], oldest first, or an empty list if the log is missing. */
    fun eventsOf(session: String): List<LoggedEvent> {
        if (!installation.events.exists()) {
            return emptyList()
        }
        return installation.events.useLines { lines ->
            lines
                .filter { session in it }
                .mapNotNull(LoggedEvent::read)
                .filter {
                    it.session ==
                        session
                }
                .toList()
        }
    }
}

/**
 * Returns the first nonempty session ID in [events], or null if none is present. Checks session ID fields in each event
 * and also accepts `id` when `type` is `session`.
 */
@Suppress("NoRawJson")
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event ->
        val keys = if (event.text("type") == SESSION_RECORD) SESSION_KEYS + "id" else SESSION_KEYS
        keys.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } }
    }

private const val ASK = "ASK "

private const val SEPARATOR = 0x1E
private val SESSION_KEYS = listOf("session_id", "thread_id", "conversation_id", "sessionID")
private const val SESSION_RECORD = "session"
