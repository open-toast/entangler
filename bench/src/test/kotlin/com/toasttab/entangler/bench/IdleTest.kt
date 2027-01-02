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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.text
import com.toasttab.entangler.harness.HookPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories

class IdleTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `spaces GCs evenly across the gap and sends shell events at the configured interval`() {
        assertThat(moments(10.0, 1, 4.0)).containsExactly(4.0 to Action.SHELL, 5.0 to Action.COLLECT, 8.0 to Action.SHELL).inOrder()
        assertThat(moments(9.0, 2, 0.0)).containsExactly(3.0 to Action.COLLECT, 6.0 to Action.COLLECT).inOrder()
        assertThat(moments(1200.0, 0, 10.0)).hasSize(120)
        assertThat(moments(10.0, 0, 0.0)).isEmpty()
        assertThat(moments(0.0, 2, 5.0)).containsExactly(0.0 to Action.COLLECT, 0.0 to Action.COLLECT)
    }

    @Test
    fun `uses code cache usage as the compiled code size`() {
        assertThat(compiledMegabytes("CodeCache: size=245760Kb, used=116543Kb, max_used=120000Kb, free=129217Kb\n bounds [0x1, 0x2]"))
            .isEqualTo(113)
        assertThat(compiledMegabytes("4242:\ncom.sun.tools.attach.AttachNotSupportedException")).isEqualTo(0)
    }

    @Test
    fun `shows the gap, wall times, analyzer timings and compiled code size per row`() {
        val inside = mapOf("spotless" to listOf(15.6, 35.7), "lint" to listOf(78.4))

        assertThat(idleRow(0.0, listOf(31.2, 60.0), inside, listOf("spotless", "detekt", "lint"), 148))
            .isEqualTo("| 0 s | 46 / 60 | 26 / 36 | 0 / 0 | 78 / 78 | 148 MB |")
        assertThat(idleRow(1200.0, emptyList(), emptyMap(), emptyList(), 5)).isEqualTo("| 1200 s | 0 / 0 | 5 MB |")
        assertThat(idleRow(0.5, emptyList(), emptyMap(), emptyList(), 5)).startsWith("| 0.5 s |")
    }

    @Test
    fun `runs GCs and shell events during each gap, then checks every file`() {
        val fake = fake()
        val file = fake.files("A.kt").resolve("A.kt")
        val arguments = listOf("--gaps", "0,0.05", "--rounds", "1", "--warm", "2", "--settle", "1", "--collections", "1", "--hooks", "0.02")

        val result = Idle(fake.client).test(listOf(file.toString()) + arguments)

        assertThat(result.stdout.lines())
            .containsExactly(
                "| Idle before the checks | Wall ms (p50 / p90) | spotless | detekt | Compiled code |",
                "|---|---|---|---|---|",
                "| 0 s | 10 / 10 | 2 / 2 | 2 / 2 | 113 MB |",
                "| 0.05 s | 10 / 10 | 2 / 2 | 2 / 2 | 113 MB |",
                "",
                "Analyzers: ms inside the analyzer, p50 / p90. Heap 23 MB used of 4096 MB committed, resident 2 MB.",
                "",
            )
            .inOrder()
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.checked).hasSize(2 + 1 + 2 * 2)
        assertThat(fake.checked.map { it.second }.toSet()).hasSize(7)
        assertThat(fake.ran.count { it == listOf("/jdk/bin/jcmd", "4242", "GC.run") }).isEqualTo(2)
        assertThat(fake.ran.count { it == listOf("/jdk/bin/jcmd", "4242", "Compiler.codecache") }).isEqualTo(2)
        assertThat(fake.ran).contains(listOf("git", "-C", file.parent.toString(), "rev-parse", "--show-toplevel"))
        val events = fake.posted.map { HookPayload.read(it)!! }
        assertThat(events).hasSize(2)
        assertThat(events.first().cwd).isEqualTo("/checkout")
        assertThat(events.first().hookEventName).isEqualTo("PostToolUse")
        assertThat(events.first().input().text("command")).isEqualTo("ls")
        assertThat(events.first().sessionId).startsWith("bench-idle-")
        assertThat(fake.time.pauses.reduce(Duration::plus)).isEqualTo(seconds(0.05))
    }

    @Test
    fun `waits 2 s between file checks only during the measured pass`() {
        val fake = fake()
        val worktree = fake.files("A.kt", "B.kt", "C.kt")
        val files = listOf("A.kt", "B.kt", "C.kt").map { worktree.resolve(it).toString() }

        val result = Idle(fake.client).test(files + listOf("--gaps", "0", "--rounds", "1", "--warm", "1", "--settle", "1"))

        assertThat(result.stderr).isEmpty()
        assertThat(fake.checked.map { it.first }).isEqualTo(files + files.first() + files + files)
        assertThat(fake.time.pauses).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2))
    }

    @Test
    fun `waits the configured interval before each round`() {
        val fake = fake()
        val file = fake.files("A.kt").resolve("A.kt")

        val result = Idle(fake.client).test(listOf(file.toString(), "--gaps", "0.1", "--rounds", "2", "--warm", "0", "--settle", "0"))

        assertThat(fake.time.pauses).containsExactly(seconds(0.1), seconds(0.1))
        assertThat(result.stdout).contains("| 0.1 s | ")
        assertThat(fake.posted).isEmpty()
    }
}
