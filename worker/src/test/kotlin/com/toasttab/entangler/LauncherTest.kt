package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.transport.Fronts
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories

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

@Timeout(60)
class LauncherTest {
    private val home = Files.createTempDirectory(Path.of("/tmp"), "launcher").toRealPath()
    private val launcher = home.resolve("bin").createDirectories().resolve("entangle")
    private val elsewhere = Files.createTempDirectory("elsewhere").toRealPath()
    private val events = CopyOnWriteArrayList<Event>()
    private val commands = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var pinged = SAID
    private val worker =
        Fronts(
            harnesses = listOf(ClaudeCode(), Codex()),
            hook = {
                events += it
                Answer(hold = "r")
            },
            admin = {
                commands += it
                if (it == listOf("ping")) pinged else SAID
            },
            check = { _, _ -> "" },
            onError = { _, failure -> throw failure },
        )

    init {
        Files.copy(Path.of(System.getProperty("entangler.launcher")), launcher)
        launcher.toFile().setExecutable(true)
    }

    @AfterEach
    fun remove() {
        worker.close()
        listOf(home, elsewhere).forEach { it.toFile().deleteRecursively() }
    }

    private fun listen() {
        worker.listenUnix(home.resolve("var/run").createDirectories().resolve("worker.sock"))
    }

    /**
     * The retry works around intermittent crashes in `/bin/dash` on some systems.
     */
    private fun run(input: String, vararg words: String, environment: Map<String, String> = emptyMap()): Ran {
        while (true) {
            val sent = events.size to commands.size
            val builder = ProcessBuilder(listOf(launcher.toString()) + words).directory(elsewhere.toFile())
            builder.environment().remove("PWD")
            builder.environment() += environment
            val process = builder.start()
            process.outputStream.use { it.write(input.toByteArray()) }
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
    fun `passes absolute paths to check and format`() {
        listen()

        listOf("check", "format").forEach { assertThat(run("", it, "a/B.kt", "/abs/C.kt").output).isEqualTo(SAID) }

        assertThat(commands).containsExactly(
            listOf("check", "$elsewhere/a/B.kt", "/abs/C.kt"),
            listOf("format", "$elsewhere/a/B.kt", "/abs/C.kt"),
        ).inOrder()
    }

    @Test
    fun `passes a path with spaces to the worker as one argument`() {
        listen()

        run("", "check", "a b/One.kt", "/c d/Two.kt")
        run("", "sync", "e f")

        assertThat(commands).containsExactly(
            listOf("check", "$elsewhere/a b/One.kt", "/c d/Two.kt"),
            listOf("sync", "$elsewhere/e f"),
        ).inOrder()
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

        assertThat(commands).containsExactly(
            listOf("sync", "$elsewhere"),
            listOf("sync", "$elsewhere/sub"),
            listOf("sync", "/abs"),
        ).inOrder()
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

    private fun started(environment: Map<String, String>): List<String> {
        val words = home.resolve("words")
        val listening = home.resolve("listening")
        val java = home.resolve("java")
        Files.writeString(
            java,
            """
            #!/bin/sh
            case "$*" in
                *-version*) echo " java.specification.version = 27" >&2 ;;
                *)
                    printf '%s' "${'$'}{LC_ALL:-}" >$home/locale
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
        Files.createFile(home.resolve("build/install/worker/lib").createDirectories().resolve("worker.jar"))
        val answering =
            thread {
                while (!Files.exists(words)) {
                    Thread.sleep(10)
                }
                listen()
                Files.createFile(listening)
            }

        val ran = run("", "start", environment = environment + ("ENTANGLER_JAVA" to java.toString()))

        answering.join()
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
        return Files.readAllLines(words)
    }

    @Test
    fun `caller's JVM options come last and override the launcher's`() {
        val words = started(mapOf("JAVA_OPTS" to "-Dfirst=1", "ENTANGLER_OPTS" to "-Xmx3g"))

        assertThat(words).containsAtLeast("-Xmx2g", "-Dfirst=1", "-Xmx3g", "com.toasttab.entangler.MainKt", "serve", home.toString()).inOrder()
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
