package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.PrintMessage
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.run
import kotlinx.serialization.json.JsonObject
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel

internal class Worker(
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

    fun eventsOf(session: String): List<JsonObject> =
        installation.eventsOf(session)
}

internal fun named(text: String, launcher: String): List<String> =
    Regex(Regex.escape(launcher) + " ([a-z-]+)").findAll(text).map { it.groupValues[1] }.toList()
