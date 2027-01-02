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
import com.toasttab.entangler.harness.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val STARTED = """{"hook_event_name":"SessionStart","session_id":"s"}"""
private const val PING = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
private const val STALLED = "buf on app/item.proto"
private val WRITTEN_AT_TEN_MINUTES = listOf("\"series\":\"heap used MB\"", "\"series\":\"hook µs|claude|SessionStart\"")
private val IDLE = Duration.ofMinutes(120)
private val SESSION_IDLE = Duration.ofMinutes(30)

/**
 * The default temporary directory can make the worker's Unix socket path too long. Use `/tmp` to keep it short. Give
 * each worker its own port because it keeps listening until the test JVM exits.
 */
@Timeout(120)
class WorkerTest(
    @param:TempDir(factory = ShortTempDir::class)
    private val temporary: Path
) {
    private val installation = temporary.resolve("worker").createDirectories().toRealPath()
    private val deadlines = FakeDeadlines()
    private val status = CompletableFuture<Int>()

    init {
        // Cache an update check before the worker starts. Its background thread skips the write if the cached result is less than an hour old, so it can't write after the test ends.
        Updates(BuildConfig.COMMIT, installation.resolve("cache/update.json"), installation, InstantSource.system()) { null }.refresh()
    }

    @AfterEach
    @Timeout(20)
    fun stop() {
        if (deadlines.size > 0 && !status.isDone) {
            ask("CMD stop\n")
            deadlines.pass(Duration.ofMillis(100))
            status.get(20, TimeUnit.SECONDS)
        }
    }

    private fun home(port: Int): Home =
        Home(
            installation,
            port,
            Directories(
                installation.resolve("logs"),
                installation.resolve("cache"),
                installation.resolve("run"),
                installation.resolve("config"),
            ),
        )

    private fun serve(port: Int) {
        val home = home(port)
        val log = WorkerLog(home.logs.resolve("worker.log"), InstantSource.system())
        val worker = Worker(home, emptyMap(), log, deadlines, deadlines::now) {}
        status.completeAsync(worker::serve) { Thread.ofVirtual().name("worker").start(it) }
        await { status.isDone || deadlines.size > 0 }
    }

    private fun logged(): List<String> =
        installation.resolve("logs/worker.log").takeIf { it.exists() }?.readLines().orEmpty().map { it.substringAfter(' ') }

    private fun connected(): SocketChannel =
        SocketChannel.open(UnixDomainSocketAddress.of(installation.resolve("run/worker.sock")))

    private fun ask(request: String): String =
        connected().use { channel ->
            channel.write(ByteBuffer.wrap(request.toByteArray()))
            Channels.newInputStream(channel).readAllBytes().decodeToString()
        }

    private fun hook() {
        assertThat(ask("HOOK claude\t$installation\n$STARTED")).isEqualTo("{}")
    }

    @Test
    fun `idle worker exits with 0 only after all harnesses close their MCP connections`() {
        serve(0)
        val held = connected()
        held.write(ByteBuffer.wrap("$PING\n".toByteArray()))
        val answered = Channels.newInputStream(held).bufferedReader().readLine()

        deadlines.pass(IDLE)
        val during = status.isDone to logged().drop(1)
        val waiting = deadlines.size
        held.close()
        await { deadlines.size > waiting }
        deadlines.pass(Duration.ZERO)

        assertThat(answered).contains(""""result":{}""")
        assertThat(during).isEqualTo(false to emptyList<String>())
        assertThat(status.join()).isEqualTo(0)
        assertThat(logged().drop(1)).containsExactly("idle exit")
    }

    @Test
    fun `worker replies to stop and allows time to send the reply before exiting with 0`() {
        serve(0)

        val answered = ask("CMD stop\n")
        deadlines.pass(Duration.ofMillis(99))
        val before = status.isDone
        deadlines.pass(Duration.ofMillis(1))

        assertThat(answered).isEqualTo("stopping\n")
        assertThat(before).isFalse()
        assertThat(status.join()).isEqualTo(0)
    }

    @Test
    fun `worker exits with code 1 and identifies the run that exceeded five minutes`() {
        val synced = SyncedRepository(temporary.resolve("synced"))
        val buf = synced.base.resolve("buf")
        val waiting = "while [ ! -e \"$0.released\" ] && kill -0 \$PPID 2>/dev/null; do sleep 0.1; done"
        buf.writeText("#!/bin/sh\ncat > /dev/null\ntouch \"$0.started\"\n$waiting\n")
        buf.toFile().setExecutable(true)
        val app = """{"path": ":app", "dir": "app", "sections": {"buf": {"dir": "app", "exe": "$buf"}}}"""
        synced.report(synced.main, """{"path": ":", "dir": ""}""", app, emptyMap())
        val file = synced.main.resolve("app/item.proto")
        file.writeText(protobuf("app"))
        serve(0)

        val checked = CompletableFuture.supplyAsync { ask("CMD check $file\n") }
        await { buf.resolveSibling("buf.started").exists() }
        deadlines.pass(Duration.ofMinutes(5) - Duration.ofMillis(1))
        val before = status.isDone
        deadlines.pass(Duration.ofMillis(1))
        buf.resolveSibling("buf.released").writeText("")

        assertThat(before).isFalse()
        assertThat(status.join()).isEqualTo(1)
        assertThat(logged()).contains("$STALLED has run for more than 5 minutes, so this worker ends and the next event starts another")
        assertThat(checked.join()).contains("entangler: check passed: 1 file, 0 findings, 0 files not analyzed")
    }

    @Test
    fun `worker serves nothing and exits with 1 if the port is in use`() {
        val taken = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

        taken.use { serve(it.localPort) }

        assertThat(status.join()).isEqualTo(1)
        assertThat(logged().single()).startsWith("error in http listener: java.net.BindException")
        assertThat(installation.resolve("run/worker.sock").exists()).isFalse()
        assertThat(installation.resolve("run/given").exists()).isFalse()
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `exits with code 1, closes the port and releases the lock if the socket listener fails to start`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        installation.resolve("run/worker.sock/held").createDirectories()

        serve(port)
        val ended = runCatching { status.join() }.getOrNull()
        val free = ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use { it.isBound }
        val locked =
            FileChannel.open(installation.resolve("run/worker.lock"), StandardOpenOption.WRITE).use { channel ->
                runCatching { channel.tryLock() }.getOrNull() != null
            }

        assertThat(ended).isEqualTo(1)
        assertThat(logged().single()).startsWith("error in startup: java.nio.file.DirectoryNotEmptyException")
        assertThat(free).isTrue()
        assertThat(locked).isTrue()
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `after a session idle interval the worker clears day-old scratch files at most once an hour`() {
        val gone = installation.resolve("cache/sync/gone").createDirectories()
        gone.resolve(".checkout").writeText("$installation/checkout-that-is-gone")
        serve(0)
        await { "deleted $gone, whose checkout is gone or unused for 14 days" in logged() }
        val stale = installation.resolve("cache/tmp").createDirectories().resolve("left")
        stale.writeText("by a worker that is gone")
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now() - Duration.ofDays(2)))

        hook()
        deadlines.pass(SESSION_IDLE + Duration.ofSeconds(31))
        val within = stale.exists()
        deadlines.pass(Duration.ofMinutes(30))
        hook()
        deadlines.pass(SESSION_IDLE - Duration.ofSeconds(1))
        val before = stale.exists()
        deadlines.pass(Duration.ofSeconds(31))

        assertThat(within).isTrue()
        assertThat(before).isTrue()
        assertThat(stale.exists()).isFalse()
        assertThat(logged()).contains("deleted $stale, unused for a day")
        assertThat(status.isDone).isFalse()
    }

    @Test
    fun `worker samples stats on events at least 30 seconds apart and writes them every 10 minutes`() {
        val written = installation.resolve("logs/stats.jsonl")
        serve(0)

        hook()
        deadlines.pass(Duration.ofMinutes(10))
        val before = written.exists()
        hook()
        await { written.exists() && WRITTEN_AT_TEN_MINUTES.all { series -> written.readLines().any { series in it } } }
        deadlines.pass(Duration.ofSeconds(40))
        hook()
        val counted = ask("CMD stats\n").lines().map { it.split(" | ") }.filter { it.size > 1 }.associate { it[0].removePrefix("| ") to it[1] }

        assertThat(before).isFalse()
        assertThat(counted).containsAtLeast("heap used MB", "2", "collecting ms per half minute", "1", "hook ms, claude, SessionStart", "3")
    }
}
