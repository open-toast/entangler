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

package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.text
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val LONG = Duration.ofMinutes(10)
private val BRIEF = Duration.ofMillis(5)

private fun shell(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

class MachineTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    private fun fifo(): Path {
        val pipe = temporary().resolve("told")
        check(Host.run(listOf("mkfifo", pipe.toString()), null).status == 0)
        return pipe
    }

    @Test
    fun `runs the command in the specified directory`() {
        val directory = temporary()

        assertThat(Host.run(shell("pwd"), directory).output.trim()).isEqualTo(directory.toString())
        assertThat(Host.run(shell("echo no >&2; exit 4"), null)).isEqualTo(Ran(4, "", "no\n"))
    }

    @Test
    fun `passes stdin and the supplied environment to the command and stops it on timeout`() {
        val directory = temporary()

        val ran = Host.fed(shell("cat; echo \$GREETING; pwd; echo error >&2; exit 3"), directory, mapOf("GREETING" to "hello"), "read\n", LONG)

        assertThat(ran).isEqualTo(Ran(3, "read\nhello\n$directory\n", "error\n"))
        assertThat(Host.fed(shell("exec sleep 600"), directory, emptyMap(), "", Duration.ofMillis(200)).status).isEqualTo(TIMED_OUT)
    }

    @Test
    fun `runs with the given environment and returns exit status, combined output and elapsed time`() {
        val outcome = Host.timed(shell("echo \$GREETING; echo error >&2; exit 3"), temporary(), mapOf("GREETING" to "hello"), LONG)

        assertThat(outcome.code).isEqualTo(3)
        assertThat(outcome.output).isEqualTo("hello\nerror\n")
        assertThat(outcome.seconds).isGreaterThan(0.0)
    }

    @Test
    fun `terminates a command when it times out`() {
        val outcome = Host.timed(shell("exec sleep 600"), temporary(), emptyMap(), Duration.ofMillis(200))

        assertThat(outcome.code).isEqualTo(TIMED_OUT)
    }

    @Test
    fun `closes session input and timestamps each JSON object in the output`() {
        val script =
            "cat; echo '{\"type\":\"a\"}'; echo not json; echo '[1]'; echo '{\"type\":\"b\"}'; " +
                "echo \"dir \$PWD \$NAMED\" >&2; exit 5"
        val directory = temporary()

        val ended = Host.session(shell(script), directory, mapOf("NAMED" to "yes"), LONG)

        assertThat(ended.events.map { it.event.text("type") }).containsExactly("a", "b").inOrder()
        assertThat(ended.events[1].at).isAtLeast(ended.events[0].at)
        assertThat(ended.seconds).isAtLeast(ended.events[1].at)
        assertThat(ended.exit).isEqualTo(5)
        assertThat(ended.errors).isEqualTo("dir $directory yes\n")
    }

    @Test
    fun `kills an overdue session even if it stops printing and keeps only the tail of stderr`() {
        val told = fifo()
        val script = "printf '%0900d' 0 >&2; echo '{}'; echo told > $told; exec sleep 600"

        val ended =
            Host.session(shell(script), Path.of("/"), emptyMap(), LONG) { end ->
                CompletableFuture.runAsync {
                    assertThat(told.readText()).isEqualTo("told\n")
                    end()
                }
            }

        assertThat(ended.events).hasSize(1)
        assertThat(ended.exit).isEqualTo(KILLED)
        assertThat(ended.errors).hasLength(800)
    }

    @Test
    fun `reads an event printed before shutdown even if the session ended before the first read`() {
        val told = fifo()
        val script = "echo '{\"type\":\"a\"}'; echo late >&2; echo told > $told; exec sleep 600"

        val ended =
            Host.session(shell(script), Path.of("/"), emptyMap(), LONG) { end ->
                assertThat(told.readText()).isEqualTo("told\n")
                end()
                CompletableFuture.completedFuture(Unit)
            }

        assertThat(ended.events.map { it.event.text("type") }).containsExactly("a")
        assertThat(ended.exit).isEqualTo(KILLED)
        assertThat(ended.errors).isEqualTo("late\n")
    }

    @Test
    fun `restarts the program with its arguments and appends its output to the log`() {
        val log = temporary().resolve("again.log")
        log.writeText("before\n")

        val exit = Host.again(listOf("project", "--help"), log)()

        assertThat(exit).isEqualTo(0)
        assertThat(log.readText()).startsWith("before\nUsage: evals project")
    }

    @Test
    fun `reports time, load and process id and waits for the requested duration`() {
        val before = Instant.now()
        val began = System.nanoTime()

        Host.pause(BRIEF)

        assertThat(System.nanoTime() - began).isAtLeast(BRIEF.toNanos())
        assertThat(Host.now()).isAtLeast(before)
        assertThat(Host.load()).isAtLeast(0.0)
        assertThat(Host.own).isEqualTo(ProcessHandle.current().pid().toString())
    }

    @Test
    fun `ends a session still running after the grace period and keeps its output`() {
        val script = "echo '{\"type\":\"a\"}'; exec >&-; exec sleep 600"

        val ended = Host.session(shell(script), Path.of("/"), emptyMap(), Duration.ofMillis(10)) { CompletableFuture.completedFuture(Unit) }

        assertThat(ended.events.map { it.event.text("type") }).containsExactly("a")
        assertThat(ended.exit).isEqualTo(KILLED)
    }

    @Test
    fun `repeats the action in the background until closed`() {
        val twice = CountDownLatch(2)

        Host.every(Duration.ofMillis(10)) { twice.countDown() }.use {
            assertThat(twice.await(10, TimeUnit.MINUTES)).isTrue()
        }
    }
}
