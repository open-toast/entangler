package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private fun sh(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

private fun childrenLeft(within: Duration): List<ProcessHandle> {
    val deadline = Instant.now() + within
    while (Instant.now() < deadline && ProcessHandle.current().children().anyMatch { it.isAlive }) {
        Thread.sleep(Duration.ofMillis(20))
    }
    return ProcessHandle.current().children().filter { it.isAlive }.toList()
}

class ProcessesTest {
    @Test
    fun `keeps stdout, stderr and exit status separate`() {
        assertThat(run(sh("echo out; echo err >&2; exit 3"))).isEqualTo(Ran(3, "out\n", "err\n"))
    }

    @Test
    fun `silent commands return empty stdout and stderr`() {
        assertThat(run(sh("true"))).isEqualTo(Ran(0, "", ""))
    }

    @Test
    fun `passes arguments without splitting them again`() {
        assertThat(run(listOf("/bin/sh", "-c", "printf '%s|' \"$@\"", "sh", "two words", "", "*")).output).isEqualTo("two words||*|")
    }

    @Test
    fun `runs the command in the specified directory`() {
        val directory = Files.createTempDirectory("processes").toRealPath()

        assertThat(run(sh("pwd -P"), directory).output.trim()).isEqualTo(directory.toString())
    }

    @Test
    fun `defaults to the current process's working directory`() {
        assertThat(run(sh("pwd -P")).output.trim()).isEqualTo(Path.of("").toRealPath().toString())
    }

    @Test
    fun `closes stdin so the command sees end of input`() {
        assertThat(run(sh("cat; echo done")).output).isEqualTo("done\n")
    }

    @Test
    fun `a command reads the supplied input and then sees EOF`() {
        assertThat(run(sh("cat; echo done"), input = "one\ntwo é\n").output).isEqualTo("one\ntwo é\ndone\n")
        assertThat(run(sh("wc -c"), input = "é").output.trim()).isEqualTo("2")
    }

    @Test
    fun `a streaming echo command returns all input even when it exceeds pipe capacity`() {
        val input = "line of input\n".repeat(50000)

        assertThat(run(listOf("cat"), input = input)).isEqualTo(Ran(0, input, ""))
    }

    @Test
    fun `a command can exit without reading its input`() {
        val input = "x".repeat(1_000_000)

        assertThat(run(sh("echo done"), input = input)).isEqualTo(Ran(0, "done\n", ""))
        assertThat(run(sh("head -c 3; exit 4"), input = input)).isEqualTo(Ran(4, "xxx", ""))
    }

    @Test
    fun `runs a command with stdin in the specified directory on time`() {
        val directory = Files.createTempDirectory("processes").toRealPath()

        assertThat(run(sh("cat; pwd"), directory, Duration.ofMinutes(1), "in ").output).isEqualTo("in $directory\n")
    }

    @Test
    fun `reads all of stdout and stderr even when both exceed pipe capacity`() {
        val ran = run(sh("head -c 300000 /dev/zero | tr '\\0' o; head -c 300000 /dev/zero | tr '\\0' e >&2"))

        assertThat(ran.output).isEqualTo("o".repeat(300000))
        assertThat(ran.errors).isEqualTo("e".repeat(300000))
    }

    @Test
    fun `returns normal results when the command finishes before its timeout`() {
        assertThat(run(sh("echo out; exit 4"), limit = Duration.ofMinutes(5))).isEqualTo(Ran(4, "out\n", ""))
    }

    @Test
    fun `kills a timed out command and reports the command and timeout`() {
        val thrown = assertThrows<IllegalStateException> { run(sh("exec sleep 600"), limit = Duration.ofMillis(200)) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.2S")
        assertThat(childrenLeft(Duration.ofSeconds(30))).isEmpty()
    }

    @Test
    fun `a custom environment replaces the inherited environment`() {
        assertThat(run(sh("echo \"\$GREETING:\$HOME\""), environment = mapOf("GREETING" to "hello")).output).isEqualTo("hello:\n")
        assertThat(run(sh("echo \"\$HOME\"")).output.trim()).isEqualTo(System.getenv("HOME"))
    }

    @Test
    fun `merging preserves stdout and stderr order and leaves stderr empty`() {
        assertThat(run(sh("echo one; echo two >&2; echo three; exit 3"), merged = true)).isEqualTo(Ran(3, "one\ntwo\nthree\n", ""))
    }

    @Test
    fun `merged output returns without waiting for a background process`() {
        val began = Instant.now()

        val ran = run(sh("sleep 20 & echo started"), merged = true)

        assertThat(ran).isEqualTo(Ran(0, "started\n", ""))
        assertThat(Duration.between(began, Instant.now())).isLessThan(Duration.ofSeconds(15))
    }

    @Test
    fun `a timeout preserves the merged output written so far`() {
        val thrown = assertThrows<TimedOut> { run(sh("echo started; exec sleep 600"), limit = Duration.ofMillis(500), merged = true) }

        assertThat(thrown.output).isEqualTo("started\n")
        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.5S")
    }

    @Test
    fun `a timeout discards output when stdout and stderr are separate`() {
        assertThat(assertThrows<TimedOut> { run(sh("exec sleep 600"), limit = Duration.ofMillis(200)) }.output).isEmpty()
    }

    @Test
    fun `returns stdout on success`() {
        assertThat(succeed(sh("echo out; echo err >&2"))).isEqualTo("out\n")
    }

    @Test
    fun `succeed runs the command in the specified directory`() {
        val directory = Files.createTempDirectory("processes").toRealPath()

        assertThat(succeed(sh("pwd -P"), directory).trim()).isEqualTo(directory.toString())
    }

    @Test
    fun `throws with the command, exit status and stderr on failure`() {
        val thrown = assertThrows<IllegalStateException> { succeed(sh("echo out; echo no >&2; exit 2")) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh -c echo out; echo no >&2; exit 2 ended with 2:\nno\n")
    }
}
