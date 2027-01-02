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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.harness.HookPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories

class ClientTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `reads outcomes, findings and times in ms for each analysis`() {
        val analyses =
            analysesOf(
                reply(analysis("lint", "SKIPPED", cached = true, found = """["3:1 NewApi m"]""", note = "no model"), analysis("detekt"))
            )

        assertThat(analyses.map { it.analyzer }).containsExactly("lint", "detekt").inOrder()
        assertThat(analyses[0].outcome).isEqualTo("SKIPPED")
        assertThat(analyses[0].cached).isTrue()
        assertThat(analyses[0].inside).isEqualTo(2.0)
        assertThat(analyses[0].total).isEqualTo(3.0)
        assertThat(analyses[0].found).hasSize(1)
        assertThat(analyses[0].note).isEqualTo("no model")
        assertThat(analyses[1]).isEqualTo(Analysis("detekt", "OK", false, 3.0, 2.0, emptyList(), null))
    }

    @Test
    fun `returns an empty list for a reply with no analyses`() {
        assertThat(analysesOf("{}")).isEmpty()
    }

    @Test
    fun `verdicts match when outcomes and findings match`() {
        val one = analysesOf(reply(analysis("lint", found = """["3:1 NewApi m"]"""))).verdicts()
        val same = analysesOf(reply(analysis("lint", cached = true, found = """["3:1 NewApi m"]"""))).verdicts()
        val other = analysesOf(reply(analysis("lint", found = """["4:1 NewApi m"]"""))).verdicts()

        assertThat(one).isEqualTo(same)
        assertThat(one).isNotEqualTo(other)
        assertThat(one.keys).containsExactly("lint")
    }

    @Test
    fun `skips blank lines and lists paths relative to the worktree`() {
        val fake = fake()
        val worktree = fake.files("a/A.kt", "B.kt")
        fake.home.resolve("files.txt").toFile().appendText("\n  \n")

        assertThat(listed(fake.home.resolve("files.txt"), worktree))
            .containsExactly(worktree.resolve("a/A.kt"), worktree.resolve("B.kt"))
            .inOrder()
    }

    @Test
    fun `reads process id, memory and GC time from worker status`() {
        assertThat(pidOf(STATUS)).isEqualTo("4242")
        assertThat(pidOf("not running")).isNull()
        assertThat(pidOf("the pid 4242")).isNull()
        assertThat(memoryOf(STATUS)).isEqualTo(Memory(23, 4096, 7))
        assertThat(memoryOf("")).isEqualTo(Memory(0, 0, 0))
        assertThat(collectionMillisOf(STATUS)).isEqualTo(42)
        assertThat(collectionMillisOf("")).isEqualTo(0)
    }

    @Test
    fun `sends the file content and its length in bytes`() {
        val fake = fake()

        val analyses = fake.client.check(Path.of("/w/A.kt"), "é\n")

        assertThat(fake.checked).containsExactly("/w/A.kt" to "é\n")
        assertThat(analyses.map { it.analyzer }).containsExactly("detekt", "spotless").inOrder()
    }

    @Test
    fun `lists a file's analyzers in table order`() {
        val fake = fake()
        fake.answer = { _, _ -> reply(analysis("lint"), analysis("detekt"), analysis("spotless"), analysis("other")) }

        assertThat(fake.client.analyzers(Path.of("/w/A.kt"), "")).containsExactly("spotless", "detekt", "lint").inOrder()
    }

    @Test
    fun `reads the worker pid, tools and resident memory from worker status and ps`() {
        val fake = fake()

        assertThat(fake.client.pid()).isEqualTo("4242")
        assertThat(fake.client.jdkTools()).isEqualTo(Path.of("/jdk/bin"))
        assertThat(fake.client.resident()).isEqualTo(2)
        assertThat(fake.ran).containsExactly(listOf("ps", "-o", "comm=", "-p", "4242"), listOf("ps", "-o", "rss=", "-p", "4242")).inOrder()
    }

    @Test
    fun `returns 0 resident memory and throws on pid lookup for a missing worker`() {
        val fake = fake()
        fake.runs = { Ran(1, "", "") }

        assertThat(fake.client.resident()).isEqualTo(0)
        fake.status = ""
        assertThrows<IllegalStateException> { fake.client.pid() }
    }

    @Test
    fun `polls the worker every 500 ms until all jobs finish`() {
        val fake = fake()
        fake.status = STATUS.replace(" 0 jobs", " 2 jobs")
        fake.time.paused = {
            if (fake.time.pauses.size == 3) {
                fake.status = STATUS
            }
        }

        fake.client.settle()

        assertThat(fake.time.pauses).isEqualTo(List(3) { Duration.ofMillis(500) })
    }

    @Test
    fun `returns immediately when the worker is idle`() {
        val fake = fake()

        fake.client.settle()

        assertThat(fake.time.pauses).isEmpty()
    }

    @Test
    fun `posts events to the worker's recorded port and times the request with the client clock`() {
        val fake = fake()

        assertThat(fake.client.post(HookPayload())).isEqualTo(0.0)

        assertThat(fake.posted).containsExactly("{}")
        assertThat(fake.client.hookUrl).isEqualTo(URI("http://127.0.0.1:47915/hook/claude"))
    }

    @Test
    fun `client runs local commands with the given directory and input and uses the system clock`() {
        val home = temporary.toRealPath().resolve("bench").createDirectories()
        val installation = Installation(home, home.resolve("run/worker.sock"), home.resolve("logs/events.jsonl"), 47915)

        val client = clientOf(installation)
        val ran = client.run(listOf("/bin/sh", "-c", "cat; pwd; echo no >&2; exit 3"), home, "read\n")

        assertThat(ran).isEqualTo(Ran(3, "read\n$home\n", "no\n"))
        assertThat(client.installation).isEqualTo(installation)
        assertThat(client.time).isSameInstanceAs(SystemTime)
        assertThat(client.eventsOf("no session")).isEmpty()
    }

    @Test
    fun `checks the files in the specified list`() {
        val fake = fake()
        val worktree = fake.files("A.kt")

        assertThat(fake.client.sources(fake.home.resolve("files.txt"), worktree)).containsExactly(worktree.resolve("A.kt"))
        assertThat(fake.client.files).isEqualTo(fake.home.resolve("bench/todo-files.txt"))
    }
}
