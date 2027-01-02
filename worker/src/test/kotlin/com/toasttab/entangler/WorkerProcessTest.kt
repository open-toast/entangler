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
import com.toasttab.entangler.log.LoggedEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val MAIN = "com.toasttab.entangler.MainKt"
private const val USAGE = "usage: serve <installation>, started by bin/entangle, which names the port and the directories\n"
private const val SETTINGS = "ENTANGLER_"

private class Ended(
    val pid: Long,
    val exit: Int,
    val errors: String
)

/**
 * The default temporary directory can make the worker's Unix socket path too long. Use `/tmp` to keep it short.
 */
@Timeout(120)
class WorkerProcessTest(
    @TempDir(factory = ShortTempDir::class)
    temporary: Path
) {
    private val installation = temporary.resolve("worker").createDirectories().toRealPath()
    private val started = mutableListOf<Process>()

    @AfterEach
    fun stop() {
        started.forEach { it.destroyForcibly().waitFor() }
    }

    private fun named(port: Int): Map<String, String> =
        mapOf("PORT" to "$port", "LOGS" to "$installation/logs", "CACHE" to "$installation/cache", "RUNTIME" to "$installation/run") +
            ("CONFIG" to "$installation/config")

    private fun start(settings: Map<String, String>, vararg arguments: String): Process {
        val java = ProcessHandle.current().info().command().orElse("java")
        val options = ManagementFactory.getRuntimeMXBean().inputArguments + "-Duser.home=$installation"
        val command = listOf(java) + options + listOf("-classpath", System.getProperty("java.class.path"), MAIN) + arguments
        val builder = ProcessBuilder(command).redirectInput(File("/dev/null")).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeIf { it.startsWith(SETTINGS) }
        builder.environment() += settings.mapKeys { SETTINGS + it.key } + ("HOME" to "$installation")
        return builder.start().also(started::add)
    }

    private fun worker(settings: Map<String, String>, vararg arguments: String): Ended {
        val process = start(settings, *arguments)
        val errors = process.errorStream.readAllBytes().decodeToString()
        return Ended(process.pid(), process.waitFor(), errors)
    }

    private fun logged(): List<String> =
        installation.resolve("logs/worker.log").takeIf { it.exists() }?.readLines().orEmpty().map { it.substringAfter(' ') }

    private fun awaitLogged(line: String) {
        val logs = installation.resolve("logs").createDirectories()
        logs.fileSystem.newWatchService().use { watching ->
            logs.register(watching, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY)
            while (line !in logged()) {
                watching.take().reset()
            }
        }
    }

    private fun ask(words: String): String =
        SocketChannel.open(UnixDomainSocketAddress.of(installation.resolve("run/worker.sock"))).use { channel ->
            channel.write(ByteBuffer.wrap("CMD $words\n".toByteArray()))
            Channels.newInputStream(channel).readAllBytes().decodeToString()
        }

    private fun hook(payload: String): String =
        SocketChannel.open(UnixDomainSocketAddress.of(installation.resolve("run/worker.sock"))).use { channel ->
            channel.write(ByteBuffer.wrap("HOOK claude\t$installation\n$payload".toByteArray()))
            Channels.newInputStream(channel).readAllBytes().decodeToString()
        }

    @Test
    fun `worker prunes stale checkout models at startup, handles a hook, reports status and stops on request`() {
        val port = ServerSocket(0).use { it.localPort }
        val gone = installation.resolve("cache/sync/gone").createDirectories()
        val kept = installation.resolve("cache/sync/kept").createDirectories()
        gone.resolve(".checkout").writeText("$installation/checkout-that-is-gone")
        kept.resolve(".checkout").writeText("$installation")

        val process = start(named(port), "serve", "$installation")
        awaitLogged("deleted $gone, whose checkout is gone or unused for 14 days")
        val pinged = ask("ping")
        val hooked = hook("""{"hook_event_name":"SessionStart","session_id":"s"}""")
        val status = ask("status")
        val stopping = ask("stop")
        val exit = process.waitFor()

        assertThat(pinged).isEqualTo("${process.pid()}\n")
        assertThat(hooked).isEqualTo("{}")
        assertThat(status).startsWith("pid ${process.pid()}, ")
        assertThat(status).contains(" port $port, mode ON, ")
        assertThat(status).contains("\nsessions 1, MCP connections 0, ")
        assertThat(
            installation.resolve("logs/events.jsonl").readLines().map { line ->
                LoggedEvent.read(line)?.let { "${it.session} ${it.harness} ${it.event}" }
            }
        )
            .containsExactly("s claude SessionStart")
        assertThat(stopping).isEqualTo("stopping\n")
        assertThat(exit).isEqualTo(0)
        assertThat(logged().first()).isEqualTo("ready pid=${process.pid()} port=$port")
        assertThat(gone.exists()).isFalse()
        assertThat(kept.exists()).isTrue()
    }

    @Test
    fun `a second worker for the same installation exits with 0 and leaves the first serving`() {
        val port = ServerSocket(0).use { it.localPort }
        val process = start(named(port), "serve", "$installation")
        awaitLogged("ready pid=${process.pid()} port=$port")
        val home = homeOf(installation, named(port).mapKeys { SETTINGS + it.key })!!

        val second = Worker(home, emptyMap(), WorkerLog(home.logs.resolve("worker.log"), InstantSource.system()), Never, ::monotonic) {}.serve()
        val pinged = ask("ping")
        val stopping = ask("stop")
        val exit = process.waitFor()

        assertThat(second).isEqualTo(0)
        assertThat(pinged).isEqualTo("${process.pid()}\n")
        assertThat(logged()).containsExactly("ready pid=${process.pid()} port=$port")
        assertThat(stopping).isEqualTo("stopping\n")
        assertThat(exit).isEqualTo(0)
    }

    @Test
    fun `with a zero idle timeout the worker starts, records hook variables for the launcher and exits`() {
        val port = ServerSocket(0).use { it.localPort }

        val ended = worker(named(port) + ("IDLE_MINUTES" to "0"), "serve", "$installation")

        assertThat(ended.exit).isEqualTo(0)
        assertThat(installation.resolve("logs/worker.log").readLines().map { it.substringAfter(' ') })
            .containsExactly("ready pid=${ended.pid} port=$port", "idle exit")
            .inOrder()
        assertThat(installation.resolve("run/given").readText()).isEqualTo("DEVIN_PROJECT_DIR devin\n")
        assertThat(Files.getPosixFilePermissions(installation.resolve("run")).map { it.name })
            .containsExactly("OWNER_READ", "OWNER_WRITE", "OWNER_EXECUTE")
        assertThat(installation.resolve("run/worker.sock").exists()).isFalse()
    }

    @Test
    fun `worker explains how to resolve a port conflict and exits with 1`() {
        val taken = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = taken.localPort

        val ended = taken.use { worker(named(port), "serve", "$installation") }

        assertThat(ended.exit).isEqualTo(1)
        assertThat(ended.errors)
            .contains(
                "entangler: port $port is taken, perhaps by another installation's worker. Stop that, or name another port in ENTANGLER_PORT.\n"
            )
        assertThat(installation.resolve("logs/worker.log").readText()).contains(" error in http listener: java.net.BindException")
        assertThat(installation.resolve("run/worker.sock").exists()).isFalse()
    }

    @Test
    fun `worker prints usage and exits with 2 if the installation or required launcher arguments are missing`() {
        val unasked = worker(named(1))
        val unnamed = worker(emptyMap(), "serve", "$installation")
        val portless = worker(named(1) - "PORT", "serve", "$installation")

        assertThat(listOf(unasked, unnamed, portless).map { it.exit }).containsExactly(2, 2, 2)
        assertThat(listOf(unasked, unnamed, portless).filterNot { it.errors.endsWith(USAGE) }).isEmpty()
        assertThat(installation.listDirectoryEntries()).isEmpty()
    }
}
