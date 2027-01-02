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
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.transport.Fronts
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

private const val PING = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
private const val PONG = """{"jsonrpc":"2.0","id":1,"result":{}}"""
private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val BLOCK = """{"decision":"block","reason":"r"}"""
private const val SAID = "said\n"

private const val TERMINATED = 143

private const val CRASHED = 139
private const val CRASH = "Segmentation fault"

private class Ran(
    val output: String,
    val errors: String,
    val exit: Int
)

private const val PORT = 47912

@Timeout(60)
class LauncherTest(
    @TempDir(factory = ShortTempDir::class)
    temporary: Path
) {
    private val home = temporary.resolve("launcher").createDirectories().toRealPath()
    private val launcher = home.resolve("bin").createDirectories().resolve("entangle")
    private val elsewhere = temporary.resolve("elsewhere").createDirectories().toRealPath()
    private val user = home.resolve("user").createDirectories()
    private val runtime = home.resolve("r")
    private val standIns = home.resolve("standins").createDirectories()
    private val events = CopyOnWriteArrayList<Event>()
    private val commands = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var pinged = SAID

    @Volatile
    private var said = SAID
    private val worker =
        Fronts(
            harnesses = listOf(ClaudeCode(), Codex()),
            hook = {
                events += it
                Answer(hold = "r")
            },
            admin = {
                commands += it
                if (it == listOf("ping")) pinged else said
            },
            check = { _, _ -> "" },
            connections = {},
            onError = { _, failure -> throw failure },
        )

    private val asked = CountDownLatch(1)

    private val replaced =
        Fronts(
            harnesses = listOf(ClaudeCode(), Codex()),
            hook = { Answer(hold = "r") },
            admin = {
                asked.countDown()
                "another\n"
            },
            check = { _, _ -> "" },
            connections = {},
            onError = { _, failure -> throw failure },
        )

    private var leaving: ServerSocketChannel? = null

    private val uid = ProcessBuilder("id", "-u").start().inputStream.readAllBytes().toString(Charsets.UTF_8).trim()

    init {
        Files.copy(Path.of(System.getProperty("entangler.launcher")), launcher)
        launcher.toFile().setExecutable(true)
    }

    @AfterEach
    fun remove() {
        worker.close()
        replaced.close()
        leaving?.close()
    }

    private val socket
        get() = runtime.resolve("entangler/$PORT").createDirectories().resolve("worker.sock")

    private fun listen() {
        worker.listenUnix(socket, Never)
    }

    private fun listenAndLeave(said: String = "") {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        leaving = server
        Thread.ofVirtual().start {
            try {
                while (true) {
                    server.accept().use { channel ->
                        val request = Channels.newInputStream(channel)
                        if ("HOOK" in readUntil(request, '\n')) {
                            readUntil(request, '}')
                        }
                        channel.write(ByteBuffer.wrap(said.toByteArray()))
                    }
                }
            } catch (_: ClosedChannelException) {
            }
        }
    }

    private fun readUntil(input: InputStream, end: Char): String {
        val read = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == end.code) {
                return read.toString()
            }
            read.append(byte.toChar())
        }
    }

    private fun named(system: String): Map<String, String> {
        val uname = standIns.resolve("uname")
        Files.writeString(uname, "#!/bin/sh\necho $system\n")
        uname.toFile().setExecutable(true)
        return mapOf("PATH" to "$standIns:/usr/bin:/bin")
    }

    private fun where(environment: Map<String, String>): Map<String, String> =
        run("", "where", environment = environment)
            .output
            .lines()
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore(' ') to it.substringAfter(' ') }

    /**
     * The retry works around intermittent crashes in `/bin/dash` on some systems.
     */
    private fun run(input: String, vararg words: String, environment: Map<String, String> = emptyMap()): Ran {
        while (true) {
            val sent = events.size to commands.size
            val builder = ProcessBuilder(listOf(launcher.toString()) + words).directory(elsewhere.toFile())
            builder.environment().remove("PWD")
            builder.environment().keys.removeIf { it.startsWith("ENTANGLER_") || it.startsWith("XDG_") }
            builder.environment() += mapOf("HOME" to user.toString(), "XDG_RUNTIME_DIR" to runtime.toString())
            builder.environment() += environment
            val process = builder.start()
            try {
                process.outputStream.use { it.write(input.toByteArray()) }
            } catch (_: IOException) {
            }
            val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
            val errors = process.errorStream.readAllBytes().toString(Charsets.UTF_8)
            val exit = process.waitFor()
            if (exit != CRASHED && CRASH !in errors) {
                return Ran(output, errors, exit)
            }
            events.subList(sent.first, events.size).clear()
            commands.subList(sent.second, commands.size).clear()
        }
    }

    @Test
    fun `sends the hook event to the worker for its harness and prints the reply`() {
        listen()

        val ran = run(STOP, "hook", "codex")

        assertThat(ran.output).isEqualTo("$BLOCK\n")
        assertThat(ran.exit).isEqualTo(0)
        assertThat(events.map { "${it.harness.name} ${it.moment} ${it.session}" }).containsExactly("codex STOP s")
    }

    @Test
    fun `hooks use the named environment variable or fall back to the working directory`() {
        listen()

        run(STOP, "hook", "codex", "PROJECT", environment = mapOf("PROJECT" to "/a b/repo"))
        run(STOP, "hook", "codex", "PROJECT")
        run(STOP, "hook", "codex", "PROJECT;echo", environment = mapOf("PROJECT" to "/a b/repo"))

        assertThat(events.map { it.cwd }).containsExactly(Path.of("/a b/repo"), elsewhere, elsewhere).inOrder()
    }

    @Test
    fun `the MCP connection survives worker replacement and ends when the harness closes it`() {
        listen()
        val builder = ProcessBuilder(launcher.toString(), "mcp").directory(elsewhere.toFile())
        builder.environment().keys.removeIf { it.startsWith("ENTANGLER_") || it.startsWith("XDG_") }
        builder.environment() += mapOf("HOME" to user.toString(), "XDG_RUNTIME_DIR" to runtime.toString())
        val bridge = builder.start()
        val replies = bridge.inputStream.bufferedReader()

        bridge.outputStream.write("$PING\n".toByteArray())
        bridge.outputStream.flush()
        val first = replies.readLine()
        worker.close()
        socket.deleteIfExists()
        replaced.listenUnix(socket, Never)
        asked.await(1, TimeUnit.MINUTES)
        bridge.outputStream.write("$PING\n".toByteArray())
        bridge.outputStream.flush()
        val second = replies.readLine()
        bridge.outputStream.close()

        assertThat(listOf(first, second)).containsExactly(PONG, PONG)
        assertThat(bridge.waitFor()).isEqualTo(0)
    }

    @Test
    fun `hook stays silent and skips the worker when a variable listed for another harness is set`() {
        listen()
        socket.resolveSibling("given").writeText("RUN_BY_DEVIN devin\nRUN_BY_CODEX codex\n1bad devin\n")

        val silent = run(STOP, "hook", "codex", environment = mapOf("RUN_BY_DEVIN" to "1"))
        val reached = events.size
        val own = run(STOP, "hook", "codex", environment = mapOf("RUN_BY_CODEX" to "1"))
        val unset = run(STOP, "hook", "codex")

        assertThat(silent.output).isEqualTo("{}\n")
        assertThat(silent.exit).isEqualTo(0)
        assertThat(reached).isEqualTo(0)
        assertThat(own.output).isEqualTo("$BLOCK\n")
        assertThat(unset.output).isEqualTo("$BLOCK\n")
        assertThat(events).hasSize(2)
    }

    @Test
    fun `a hook without a harness sends no events`() {
        listen()

        val ran = run(STOP, "hook")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(events).isEmpty()
    }

    @Test
    fun `exits silently and successfully when the hook can't reach or start a worker`() {
        val ran = run(STOP, "hook", "claude")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `hook exits successfully without a message if the worker disconnects before replying`() {
        listenAndLeave()

        val ran = run(STOP, "hook", "claude")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `hook discards incomplete worker replies`() {
        listenAndLeave(BLOCK.dropLast(1))

        val ran = run(STOP, "hook", "claude")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `command fails and reports a disconnect before the worker replies`() {
        listenAndLeave()
        val logs = where(emptyMap()).getValue("logs")

        val ran = listOf(run("", "check", "A.kt"), run("", "format", "A.kt"), run("", "sync"), run("", "status"), run("", "mode"), run(""))

        ran.forEach {
            assertThat(it.output).isEmpty()
            assertThat(it.errors).isEqualTo("entangler: the worker went away before it answered; see $logs/worker.log\n")
            assertThat(it.exit).isEqualTo(1)
        }
    }

    @Test
    fun `command fails without printing an incomplete worker reply`() {
        listenAndLeave("A.kt\n  detekt     OK\n")

        val ran = run("", "check", "A.kt")

        assertThat(ran.output).isEmpty()
        assertThat(ran.errors).startsWith("entangler: the worker went away before it answered")
        assertThat(ran.exit).isEqualTo(1)
    }

    @Test
    fun `accepts a complete empty reply`() {
        said = ""
        listen()
        Files.writeString(elsewhere.resolve("A.kt"), "")

        val ran = run("", "check", "A.kt")

        assertThat(ran.output + ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `check prints the worker's reply and fails for a missing file`() {
        said = "$elsewhere/Gone.kt: no such file\n"
        listen()
        Files.writeString(elsewhere.resolve("A.kt"), "")

        val ran = run("", "check", "A.kt", "Gone.kt")

        assertThat(ran.output).isEqualTo(said)
        assertThat(ran.exit).isEqualTo(1)
        assertThat(commands).containsExactly(listOf("check", "$elsewhere/A.kt", "$elsewhere/Gone.kt"))
    }

    @Test
    fun `check takes its exit code from the last line of the worker reply`() {
        listen()
        Files.writeString(elsewhere.resolve("A.kt"), "")
        val endings = listOf("passed", "found problems", "incomplete", "failed")

        val ran =
            endings.map { ending ->
                said = "A.kt\n  detekt     OK\nentangler: check $ending: 1 file, 0 findings, 0 files not analyzed\n"
                run("", "check", "A.kt").also { assertThat(it.output).isEqualTo(said) }
            }

        assertThat(ran.map { it.exit }).containsExactly(0, 3, 4, 1).inOrder()
    }

    @Test
    fun `format takes its exit code from the last line of the worker reply`() {
        listen()
        val endings = listOf("passed", "found problems", "incomplete", "failed")

        val ran =
            endings.map { ending ->
                said = "A.kt: formatted\nentangler: format $ending: 1 file, 1 rewritten, 0 with problems left, 0 not formatted\n"
                run("", "format", "A.kt").also { assertThat(it.output).isEqualTo(said) }
            }

        assertThat(ran.map { it.exit }).containsExactly(0, 3, 4, 1).inOrder()
    }

    @Test
    fun `check exits with 0 if the worker reply lacks a valid check summary on the last line`() {
        listen()
        Files.writeString(elsewhere.resolve("A.kt"), "")
        val answers =
            listOf(
                "A.kt\n  detekt     OK\n    1:1 Rule: entangler: check found problems: 1 file\n",
                "entangler: check found problems: 1 file\nA.kt\n",
                "entangler: format found problems: 1 file\n",
                "entangler: check found problems\n",
            )

        val ran =
            answers.map {
                said = it
                run("", "check", "A.kt")
            }

        assertThat(ran.map { it.output }).containsExactlyElementsIn(answers).inOrder()
        assertThat(ran.map { it.exit }).containsExactly(0, 0, 0, 0).inOrder()
    }

    @Test
    fun `passes absolute paths to check and format`() {
        listen()

        listOf("check", "format").forEach { assertThat(run("", it, "a/B.kt", "/abs/C.kt").output).isEqualTo(SAID) }

        assertThat(commands)
            .containsExactly(
                listOf("check", "$elsewhere/a/B.kt", "/abs/C.kt"),
                listOf("format", "$elsewhere/a/B.kt", "/abs/C.kt"),
            )
            .inOrder()
    }

    @Test
    fun `classpath makes the file path absolute and preserves trailing arguments`() {
        listen()

        run("", "classpath", "a/B.kt")
        run("", "classpath", "a b/C.kt", "lint")
        run("", "classpath", "/abs/D.kt", "lint")
        run("", "classpath")
        run("", "classpath", "--help")
        val tabbed = run("", "classpath", "a\t/other/checkout/B.kt")

        assertThat(commands)
            .containsExactly(
                listOf("classpath", "$elsewhere/a/B.kt"),
                listOf("classpath", "$elsewhere/a b/C.kt", "lint"),
                listOf("classpath", "/abs/D.kt", "lint"),
                listOf("classpath"),
                listOf("help"),
            )
            .inOrder()
        assertThat(tabbed.exit).isEqualTo(2)
    }

    @Test
    fun `passes a path with spaces to the worker as one argument`() {
        listen()

        run("", "check", "a b/One.kt", "/c d/Two.kt")
        run("", "sync", "e f")

        assertThat(commands)
            .containsExactly(
                listOf("check", "$elsewhere/a b/One.kt", "/c d/Two.kt"),
                listOf("sync", "$elsewhere/e f"),
            )
            .inOrder()
    }

    @Test
    fun `rejects tabs and line breaks in paths to avoid splitting the worker request`() {
        listen()

        val tabbed = run("", "format", "a\t/other/checkout/B.kt")
        val broken = run("", "check", "a\nb.kt")

        assertThat(tabbed.exit).isEqualTo(2)
        assertThat(tabbed.errors).startsWith("entangler: a path with a tab or a line break in it cannot be sent to the worker")
        assertThat(broken.exit).isEqualTo(2)
        assertThat(commands).isEmpty()
    }

    @Test
    fun `shows help without syncing, checking or formatting when an option replaces a file`() {
        listen()

        run("", "sync", "--help")
        run("", "check", "-h", "One.kt")

        assertThat(commands).containsExactly(listOf("help"), listOf("help")).inOrder()
    }

    @Test
    fun `sync uses the current directory or a path relative to it`() {
        listen()

        run("", "sync")
        run("", "sync", "sub")
        run("", "sync", "/abs")

        assertThat(commands)
            .containsExactly(
                listOf("sync", "$elsewhere"),
                listOf("sync", "$elsewhere/sub"),
                listOf("sync", "/abs"),
            )
            .inOrder()
    }

    @Test
    fun `forwards other commands unchanged and requests help when given no command`() {
        listen()

        run("", "mode", "off")
        run("")

        assertThat(commands).containsExactly(listOf("mode", "off"), listOf("help")).inOrder()
    }

    @Test
    fun `start leaves a responsive worker alone`() {
        listen()

        val ran = run("", "start")

        assertThat(ran.exit).isEqualTo(0)
        assertThat(ran.errors).isEmpty()
        assertThat(commands).containsExactly(listOf("ping"))
    }

    private fun started(
        environment: Map<String, String>,
        built: String = "build/install/worker/lib",
        java: Path = home.resolve("java"),
        named: Boolean = true,
    ): List<String> {
        val words = home.resolve("words")
        val listening = home.resolve("listening")
        Files.writeString(
            java,
            """
            #!/bin/sh
            case "$*" in
                *-version*) echo " java.specification.version = 27" >&2 ;;
                *)
                    printf '%s' "${'$'}{LC_ALL:-}" >$home/locale
                    printf '%s\n' "${'$'}ENTANGLER_PORT" "${'$'}ENTANGLER_LOGS" "${'$'}ENTANGLER_CACHE" "${'$'}ENTANGLER_RUNTIME" \
                        "${'$'}ENTANGLER_CONFIG" >$home/named
                    echo printed
                    printf '%s\n' "$@" >$words.next
                    mv $words.next $words
                    while [ -d $home ] && [ ! -e $listening ]; do
                        sleep 0.1
                    done
                    ;;
            esac
            """.trimIndent() + "\n"
        )
        java.toFile().setExecutable(true)
        Files.createFile(home.resolve(built).createDirectories().resolve("worker.jar"))
        val answering =
            thread {
                await { Files.exists(words) }
                listen()
                Files.createFile(listening)
            }

        val ran = run("", "start", environment = if (named) environment + ("ENTANGLER_JAVA" to java.toString()) else environment)

        answering.join()
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
        return Files.readAllLines(words)
    }

    @Test
    fun `worker defaults to the JDK recorded in the installation at build time`() {
        val jdk = home.resolve("jdk")
        val installation = home.resolve("build/install/worker").createDirectories()
        Files.writeString(installation.resolve("java-home"), "$jdk\n")

        val words = started(emptyMap(), java = jdk.resolve("bin").createDirectories().resolve("java"), named = false)

        assertThat(words).contains("com.toasttab.entangler.MainKt")
    }

    @Test
    fun `caller's JVM options come last and override the launcher's`() {
        val words = started(mapOf("JAVA_OPTS" to "-Dfirst=1", "ENTANGLER_OPTS" to "-Xmx3g"))

        assertThat(words)
            .containsAtLeast("-Xms4g", "-Xmx4g", "-Dfirst=1", "-Xmx3g", "com.toasttab.entangler.MainKt", "serve", home.toString())
            .inOrder()
    }

    @Test
    fun `all launchers put JVM options from settings between launcher and caller options`() {
        val settings = home.resolve("settings").createDirectories()
        Files.writeString(settings.resolve("jvm-options"), "-XX:MaxMetaspaceSize=3g\n-Dkept=1\n")

        val words = started(mapOf("ENTANGLER_CONFIG" to settings.toString(), "ENTANGLER_OPTS" to "-Xmx3g"))

        assertThat(words)
            .containsAtLeast("-XX:MaxMetaspaceSize=1g", "-XX:MaxMetaspaceSize=3g", "-Dkept=1", "-Xmx3g", "com.toasttab.entangler.MainKt")
            .inOrder()
    }

    @Test
    fun `a source checkout runs the locally built worker with its extension jars`() {
        assertThat(started(emptyMap())).containsAtLeast("-cp", "$home/build/install/worker/lib/*:$home/extensions/*").inOrder()
    }

    @Test
    fun `a distribution runs the worker from lib next to the launcher directory with its extension jars`() {
        assertThat(started(emptyMap(), built = "lib")).containsAtLeast("-cp", "$home/lib/*:$home/extensions/*").inOrder()
    }

    @Test
    fun `passes the port and paths, logs worker output and restricts only the runtime directory to the owner`() {
        started(emptyMap())
        val named = where(emptyMap())

        assertThat(Files.readAllLines(home.resolve("named")))
            .containsExactly("$PORT", named["logs"], named["cache"], named["runtime"], named["config"])
            .inOrder()
        assertThat(Files.readString(Path.of(named.getValue("logs"), "worker.out"))).isEqualTo("printed\n")
        assertThat(Files.getPosixFilePermissions(Path.of(named.getValue("runtime"))).map { it.name }).containsExactly(
            "OWNER_READ",
            "OWNER_WRITE",
            "OWNER_EXECUTE"
        )
        assertThat(named.getValue("logs")).startsWith("$user/")
        assertThat(Files.exists(home.resolve("var"))).isFalse()
    }

    @Test
    fun `rotates worker output above 8 MB and replaces the previous backup`() {
        val logs = home.resolve("logs").createDirectories()
        Files.write(logs.resolve("worker.out"), ByteArray(8 * 1024 * 1024 + 1))
        Files.writeString(logs.resolve("worker.1.out"), "earlier")

        started(mapOf("ENTANGLER_LOGS" to logs.toString()))

        assertThat(Files.size(logs.resolve("worker.1.out"))).isEqualTo(8L * 1024 * 1024 + 1)
        assertThat(Files.readString(logs.resolve("worker.out"))).isEqualTo("printed\n")
    }

    @Test
    fun `keeps worker output in place up to 8 MB`() {
        val logs = home.resolve("logs").createDirectories()
        Files.writeString(logs.resolve("worker.out"), "before\n")

        started(mapOf("ENTANGLER_LOGS" to logs.toString()))

        assertThat(Files.readString(logs.resolve("worker.out"))).isEqualTo("before\nprinted\n")
        assertThat(Files.exists(logs.resolve("worker.1.out"))).isFalse()
    }

    @Test
    fun `on macOS logs, cache and settings go under the user's Library by port`() {
        val named = where(named("Darwin") + mapOf("ENTANGLER_PORT" to "47999", "XDG_RUNTIME_DIR" to "", "TMPDIR" to "$home/t/"))

        assertThat(named).containsExactly(
            "port", "47999",
            "logs", "$user/Library/Logs/entangler/47999",
            "cache", "$user/Library/Caches/entangler/47999",
            "runtime", "$home/t/entangler-$uid/47999",
            "config", "$user/Library/Application Support/entangler/47999",
            "socket", "$home/t/entangler-$uid/47999/worker.sock",
        )
    }

    @Test
    fun `outside macOS uses XDG directories with defaults under the user's home`() {
        val usual = where(named("Linux"))
        val set = mapOf("XDG_STATE_HOME" to "/x/state", "XDG_CACHE_HOME" to "/x/cache", "XDG_CONFIG_HOME" to "/x/config")
        val moved = where(named("Linux") + set)

        assertThat(usual).containsExactly(
            "port", "$PORT",
            "logs", "$user/.local/state/entangler/$PORT",
            "cache", "$user/.cache/entangler/$PORT",
            "runtime", "$runtime/entangler/$PORT",
            "config", "$user/.config/entangler/$PORT",
            "socket", "$runtime/entangler/$PORT/worker.sock",
        )
        assertThat(moved - "socket" - "runtime" - "port").containsExactly(
            "logs",
            "/x/state/entangler/$PORT",
            "cache",
            "/x/cache/entangler/$PORT",
            "config",
            "/x/config/entangler/$PORT",
        )
    }

    @Test
    fun `uses directory overrides from the environment as given`() {
        val set =
            mapOf(
                "ENTANGLER_LOGS" to "/x/logs",
                "ENTANGLER_CACHE" to "/x/cache",
                "ENTANGLER_RUNTIME" to "/x/run",
                "ENTANGLER_CONFIG" to "/x/config"
            )

        assertThat(where(set) - "port").containsExactly(
            "logs", "/x/logs",
            "cache", "/x/cache",
            "runtime", "/x/run",
            "config", "/x/config",
            "socket", "/x/run/worker.sock",
        )
    }

    @Test
    fun `the environment overrides var-port in a checkout and distributions ignore var-port`() {
        Files.writeString(home.resolve("var").createDirectories().resolve("port"), "47914\n")

        val checkout = where(emptyMap())["port"]
        val named = where(mapOf("ENTANGLER_PORT" to "47916"))["port"]
        Files.createFile(home.resolve("lib").createDirectories().resolve("worker.jar"))
        val distribution = where(emptyMap())["port"]
        val refused = run("", "where", environment = mapOf("ENTANGLER_PORT" to "http"))

        assertThat(listOf(checkout, named, distribution)).containsExactly("47914", "47916", "$PORT").inOrder()
        assertThat(refused.errors).isEqualTo("entangler: ENTANGLER_PORT is not a port: http\n")
        assertThat(refused.exit).isEqualTo(2)
    }

    @Test
    fun `falls back to tmp if the temporary directory makes the socket path too long`() {
        val long = "$home/${"t".repeat(80)}"

        val named = where(mapOf("XDG_RUNTIME_DIR" to "", "TMPDIR" to long))

        assertThat(named["socket"]).isEqualTo("/tmp/entangler-$uid/$PORT/worker.sock")
    }

    @Test
    fun `rejects a runtime directory override that makes the socket path too long`() {
        val long = "/tmp/${"r".repeat(100)}"

        val ran = run(STOP, "hook", "claude", environment = mapOf("ENTANGLER_RUNTIME" to long))

        assertThat(ran.errors).isEqualTo(
            "entangler: a Unix socket's path can have 103 bytes, and $long/worker.sock has more. " +
                "Name a shorter directory in ENTANGLER_RUNTIME.\n"
        )
        assertThat(ran.exit).isEqualTo(1)
    }

    @Test
    fun `a distribution skips builds and git updates and explains how to update`() {
        Files.createFile(home.resolve("lib").createDirectories().resolve("worker.jar"))

        val built = run("", "build")
        val updated = run("", "update")

        assertThat(built.errors)
            .isEqualTo("entangler: this installation has no source to build. It is updated by installing a newer release in its place.\n")
        assertThat(updated.errors)
            .isEqualTo("entangler: this installation is not a git checkout. It is updated by installing a newer release in its place.\n")
        assertThat(listOf(built.exit, updated.exit)).containsExactly(1, 1)
        assertThat(commands).isEmpty()
    }

    @Test
    fun `worker JVM disables periodic garbage collection`() {
        assertThat(started(emptyMap()).filter { "PeriodicGC" in it }).isEmpty()
    }

    @Test
    fun `sets a UTF-8 locale for a worker started without one`() {
        started(mapOf("LC_ALL" to "", "LC_CTYPE" to "", "LANG" to "C"))

        assertThat(Files.readString(home.resolve("locale"))).isEqualTo("C.UTF-8")
    }

    @Test
    fun `preserves the worker's existing UTF-8 locale`() {
        started(mapOf("LC_ALL" to "", "LC_CTYPE" to "", "LANG" to "en_US.UTF-8"))

        assertThat(Files.readString(home.resolve("locale"))).isEmpty()
    }

    @Test
    fun `reports when netcat is missing or lacks Unix socket support`() {
        listen()
        val without = home.resolve("without").createDirectories()
        val unable = home.resolve("unable").createDirectories()
        val netcat = unable.resolve("nc")
        Files.writeString(netcat, "#!/bin/sh\necho 'usage: nc [-46lu] [-p port] host port' >&2\nexit 1\n")
        netcat.toFile().setExecutable(true)

        val missing = run("", "start", environment = mapOf("PATH" to without.toString()))
        val limited = run("", "status", environment = mapOf("PATH" to "$unable:/usr/bin:/bin"))

        assertThat(missing.errors).isEqualTo("entangler: needs a netcat with -U as nc on the path: OpenBSD netcat or ncat\n")
        assertThat(missing.exit).isEqualTo(1)
        assertThat(limited.errors).isEqualTo(missing.errors)
        assertThat(limited.exit).isEqualTo(1)
        assertThat(commands).isEmpty()
    }

    @Test
    fun `shows how to build when no worker is running or built`() {
        val ran = run("", "status")

        assertThat(ran.errors).isEqualTo("entangler: not built yet. Run: $launcher build\n")
        assertThat(ran.exit).isEqualTo(1)
    }

    @Test
    fun `signals the worker process if it keeps running after a stop request`() {
        val stays = ProcessBuilder("sleep", "60").start()
        pinged = "${stays.pid()}\n"
        listen()

        val ran = run("", "stop")

        assertThat(ran.exit).isEqualTo(0)
        assertThat(ran.output + ran.errors).isEmpty()
        assertThat(commands).containsExactly(listOf("ping"), listOf("stop")).inOrder()
        assertThat(stays.waitFor()).isEqualTo(TERMINATED)
    }

    @Test
    fun `stop does nothing when no worker is running`() {
        val ran = run("", "stop")

        assertThat(ran.output).isEmpty()
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }
}
