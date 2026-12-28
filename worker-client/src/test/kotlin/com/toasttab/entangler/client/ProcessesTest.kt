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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun sh(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

private val POLL = Duration.ofMillis(10)

class ProcessesTest {
    @TempDir
    lateinit var temporary: Path

    private val directory: Path
        get() = temporary.toRealPath()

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
    fun `kills a timed-out command and reports the command and timeout without output`() {
        val thrown = assertThrows<TimedOut> { run(sh("exec sleep 600"), limit = Duration.ofMillis(200)) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.2S")
        assertThat(thrown.output).isEmpty()
        thrown.ended.onExit().get()
        assertThat(thrown.ended.isAlive).isFalse()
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
        val release = directory.resolve("release")
        val pid = directory.resolve("pid")
        val waiting = "i=0; while [ ! -e $release ] && [ \$i -lt 6000 ]; do sleep 0.1; i=\$((i+1)); done"

        val ran = run(sh("($waiting) & echo \$! > $pid; echo started"), merged = true)

        val left = ProcessHandle.of(pid.readText().trim().toLong()).orElseThrow()
        assertThat(ran).isEqualTo(Ran(0, "started\n", ""))
        assertThat(left.isAlive).isTrue()
        release.writeText("")
        left.onExit().get()
    }

    @Test
    fun `a timeout preserves the merged output written so far`() {
        val written = directory.resolve("written")
        val limit = Duration.ofMillis(500)

        val thrown =
            assertThrows<TimedOut> {
                run(sh("echo started; touch $written; exec sleep 600"), null, limit, "", null, true) { process, _ ->
                    while (!written.exists() && process.isAlive) {
                        Thread.sleep(POLL)
                    }
                    false
                }
            }

        assertThat(thrown.output).isEqualTo("started\n")
        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.5S")
        thrown.ended.onExit().get()
    }

    @Test
    fun `returns stdout when the command succeeds`() {
        assertThat(run(sh("echo out; echo err >&2")).orFail(sh("unused"))).isEqualTo("out\n")
    }

    @Test
    fun `a failed command throws an exception with the command, exit status and stderr`() {
        val command = sh("echo out; echo no >&2; exit 2")

        val thrown = assertThrows<IllegalStateException> { run(command).orFail(command) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh -c echo out; echo no >&2; exit 2 ended with 2:\nno\n")
    }
}
