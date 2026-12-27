package com.toasttab.entangler.regression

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
