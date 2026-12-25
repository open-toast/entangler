package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.transport.Fronts
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val BLOCK = """{"decision":"block","reason":"r"}"""
private const val SAID = "said\n"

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
    private val events = CopyOnWriteArrayList<HookEvent>()
    private val commands = CopyOnWriteArrayList<List<String>>()
    private val worker =
        Fronts(
            hook = {
                events += it
                BLOCK
            },
            admin = {
                commands += it
                SAID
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
        listOf(home, elsewhere).forEach { it.toFile().deleteRecursively() }
    }

    private fun listen() {
        worker.listenUnix(home.resolve("var/run").createDirectories().resolve("worker.sock"))
    }

    private fun run(input: String, vararg words: String): Ran {
        val builder = ProcessBuilder(listOf(launcher.toString()) + words).directory(elsewhere.toFile())
        builder.environment().remove("PWD")
        val process = builder.start()
        process.outputStream.use { it.write(input.toByteArray()) }
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        val errors = process.errorStream.readAllBytes().toString(Charsets.UTF_8)
        return Ran(output, errors, process.waitFor())
    }

    @Test
    fun `sends the hook event to the worker for its harness and prints the reply`() {
        listen()

        val ran = run(STOP, "hook", "codex")

        assertThat(ran.output).isEqualTo("$BLOCK\n")
        assertThat(ran.exit).isEqualTo(0)
        assertThat(events.map { "${it.harness} ${it.name} ${it.session}" }).containsExactly("codex Stop s")
    }

    @Test
    fun `exits silently and successfully when the hook can't reach or start a worker`() {
        val ran = run(STOP, "hook", "claude")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `passes absolute paths to check, format and verify`() {
        listen()

        listOf("check", "format", "verify").forEach { assertThat(run("", it, "a/B.kt", "/abs/C.kt").output).isEqualTo(SAID) }

        assertThat(commands).containsExactly(
            listOf("check", "$elsewhere/a/B.kt", "/abs/C.kt"),
            listOf("format", "$elsewhere/a/B.kt", "/abs/C.kt"),
            listOf("verify", "$elsewhere/a/B.kt", "/abs/C.kt"),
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
    fun `sync and repo check use the current directory or a path relative to it`() {
        listen()

        run("", "sync")
        run("", "sync", "sub")
        run("", "repo-check", "sub", "reuse")
        run("", "repo-check", "/abs")

        assertThat(commands).containsExactly(
            listOf("sync", "$elsewhere"),
            listOf("sync", "$elsewhere/sub"),
            listOf("repo-check", "$elsewhere/sub", "reuse"),
            listOf("repo-check", "/abs"),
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

    @Test
    fun `shows how to build when no worker is running or built`() {
        val ran = run("", "status")

        assertThat(ran.errors).isEqualTo("entangler: not built yet. Run: $launcher build\n")
        assertThat(ran.exit).isEqualTo(1)
    }

    @Test
    fun `stop does nothing when no worker is running`() {
        val ran = run("", "stop")

        assertThat(ran.output).isEmpty()
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }
}
