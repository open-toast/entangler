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
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/A.kt"
private const val OTHER_SOURCE = "app/src/main/kotlin/B.kt"
private const val OUT = "-Dentangler.out="

private val START = Instant.parse("2100-01-01T00:00:00Z")

private class Held : SyncRunner {
    private val begun = Semaphore(0)
    val runs = AtomicInteger()
    val stopped = AtomicInteger()
    val commands = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var gate = CompletableFuture<Unit>()

    fun awaitRun() {
        assertThat(begun.tryAcquire(2, TimeUnit.MINUTES)).isTrue()
    }

    fun finish() {
        gate.complete(Unit)
    }

    @OptIn(ExperimentalPathApi::class)
    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        gate = CompletableFuture()
        commands += command
        runs.incrementAndGet()
        begun.release()
        CompletableFuture.anyOf(gate, stop).get()
        if (stop.isDone) {
            stopped.incrementAndGet()
        }
        val out = Path.of(command.first { it.startsWith(OUT) }.removePrefix(OUT))
        directory.resolve("reported").copyToRecursively(out, followLinks = false, overwrite = true)
        return 0
    }
}

private class Queued {
    val synced = SyncedRepository()
    val gradle = Held()
    val log = CopyOnWriteArrayList<String>()

    @Volatile
    var now: Instant = START
    val wirings: Wirings = synced.wirings(gradle, { now }, log::add)

    fun need(relPath: String = SOURCE) {
        wirings.need(synced.worktree, relPath)
    }

    fun finishAll() {
        gradle.finish()
        await { wirings.underWay() == 0 }
    }

    fun asked(): Int =
        log.count { " asked for: " in it }
}

class SyncQueueTest {
    @Test
    fun `sync runs Gradle quietly without the build cache or a build scan`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(queued.gradle.commands.first()).containsAtLeast("--no-build-cache", "--no-scan", "--console=plain", "-q")
    }

    @Test
    fun `a sync keeps the same identity from the queue through execution`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        queued.need()

        val waiting = queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.pending
        queued.now = START.plusSeconds(60)
        queued.gradle.finish()
        queued.gradle.awaitRun()
        val running = queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.pending
        queued.finishAll()

        assertThat(running).isSameInstanceAs(waiting)
        assertThat(queued.wirings.syncing(queued.synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `logs which sync a queued sync waits for and reports it on request until the queued sync starts`() {
        val queued = Queued()
        val main = queued.synced.worktree
        val other = linkedTo(queued.synced.main)
        val third = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.synced.report(third.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        third.root.resolve("settings.gradle").writeText("include ':app'\n// a third build logic\n")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        val alone = queued.wirings.syncing(other, SOURCE)!!.held
        queued.now = START.plusSeconds(40)

        queued.need()
        queued.wirings.need(third, SOURCE)
        val second = queued.wirings.syncing(main, SOURCE)!!.held
        val last = queued.wirings.syncing(third, SOURCE)!!.held
        queued.gradle.finish()
        queued.gradle.awaitRun()
        val begun = queued.wirings.syncing(main, SOURCE)!!.held
        queued.now = START.plusSeconds(100)
        val next = queued.wirings.syncing(third, SOURCE)!!.held
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.finishAll()

        val after = "begins after the sync of ${other.root} ., which has run for 40 s"
        assertThat(alone).isNull()
        assertThat(second).isEqualTo(after)
        assertThat(last).isEqualTo("$after, and after 1 more asked for before it")
        assertThat(begun).isNull()
        assertThat(next).isEqualTo("begins after the sync of ${main.root} ., which has run for 60 s")
        assertThat(queued.log.filter { " asked for: " in it }.map { it.substringAfter("; it ", "") })
            .containsExactly("", after, "$after, and after 1 more asked for before it")
            .inOrder()
    }

    @Test
    fun `logs a duplicate sync request skipped during cooldown and its retry time only once`() {
        val queued = Queued()
        val extra = "app/src/extra/kotlin/E.kt"
        queued.synced.report(
            queued.synced.main,
            """{"path": ":", "dir": "", "script": "build.gradle"}""",
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sets": ["main"]}""",
            emptyMap()
        )
        queued.synced.main.resolve(extra).createParentDirectories().writeText("class E\n")
        queued.need(extra)
        queued.gradle.awaitRun()
        queued.finishAll()
        val standing = queued.wirings.outdated(queued.synced.worktree, extra).map { it.second }
        queued.now = START.plusSeconds(600)

        repeat(3) { queued.need(extra) }

        assertThat(standing).containsExactly("app/src/extra was added since it was synced")
        assertThat(queued.wirings.underWay()).isEqualTo(0)
        assertThat(queued.asked()).isEqualTo(1)
        assertThat(queued.log.filter { " is not asked for " in it })
            .containsExactly(
                "sync of ${queued.synced.main} . is not asked for before 2100-01-01T00:30:00Z: app/src/extra was added since it was " +
                    "synced, and what a sync reads for it is as it was for the sync asked for at 2100-01-01T00:00:00Z"
            )
    }

    @Test
    fun `ignores duplicate requests while a sync is queued`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()

        repeat(3) { queued.need() }
        queued.need(OTHER_SOURCE)

        assertThat(queued.wirings.underWay()).isEqualTo(2)
        assertThat(queued.asked()).isEqualTo(2)
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.finishAll()
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
    }

    @Test
    fun `a queued sync reads current file contents when it starts`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        queued.need()

        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync waited\n")
        queued.need()
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.need()
        queued.finishAll()

        assertThat(queued.gradle.stopped.get()).isEqualTo(0)
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `requests covered by a running sync start no extra sync`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        repeat(3) { queued.need() }
        queued.need(OTHER_SOURCE)
        queued.finishAll()

        assertThat(queued.gradle.runs.get()).isEqualTo(1)
        assertThat(queued.gradle.stopped.get()).isEqualTo(0)
        assertThat(queued.synced.models()).hasSize(1)
    }

    @Test
    fun `a build script edit cancels sync, saves nothing and triggers one retry despite repeated requests`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        repeat(3) { queued.need() }
        queued.gradle.awaitRun()

        assertThat(queued.gradle.stopped.get()).isEqualTo(1)
        assertThat(queued.synced.models()).isEmpty()
        assertThat(queued.log.filter { " is stopped: " in it }).hasSize(1)
        assertThat(queued.log.single { " so the sync was stopped and nothing was stored" in it }).isNotEmpty()
        assertThat(queued.wirings.underWay()).isEqualTo(1)
        queued.finishAll()
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
        assertThat(queued.asked()).isEqualTo(2)
        assertThat(queued.synced.models()).hasSize(1)
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `keeps the build marked as syncing between a stopped sync and the next request`() {
        val synced = SyncedRepository()
        val gradle = Held()
        val armed = AtomicInteger(-1)
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        synced.asked = { root, arguments ->
            if (Thread.currentThread().name == "sync" && "--others" in arguments && armed.getAndDecrement() == 0) {
                reached.countDown()
                release.await()
            }
            gitOutput(root, arguments)
        }
        val wirings = synced.wirings(gradle, { START }) {}
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()
        synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        armed.set(0)
        wirings.need(synced.worktree, SOURCE)
        reached.await()
        var between: Wirings.Syncing? = null
        val asking = Thread { between = wirings.syncing(synced.worktree, SOURCE) }

        asking.start()
        while (asking.state != Thread.State.TERMINATED && asking.state != Thread.State.BLOCKED) {
            Thread.onSpinWait()
        }
        val outdated = wirings.outdated(synced.worktree, SOURCE)
        release.countDown()
        asking.join()
        gradle.awaitRun()
        gradle.finish()
        wirings.settle(synced.worktree, SOURCE, Duration.ofMinutes(2))

        assertThat(outdated).isNotEmpty()
        assertThat(between).isNotNull()
        assertThat(gradle.stopped.get()).isEqualTo(1)
    }

    @Test
    fun `editing a version catalog or build logic file cancels the running sync`() {
        for (written in listOf("gradle/libs.versions.toml", "build.gradle")) {
            val queued = Queued()
            queued.need()
            queued.gradle.awaitRun()

            Files.setLastModifiedTime(queued.synced.main.resolve(written), FileTime.from(START.plusSeconds(1)))
            queued.now = START.plusSeconds(2)
            queued.need()
            queued.gradle.awaitRun()

            assertThat(queued.gradle.stopped.get()).isEqualTo(1)
            assertThat(queued.synced.models()).isEmpty()
            queued.finishAll()
            assertThat(queued.gradle.runs.get()).isEqualTo(2)
            assertThat(queued.synced.models()).hasSize(1)
        }
    }

    @Test
    fun `cancelling the replacement sync starts one more sync`() {
        val queued = Queued()
        val script = queued.synced.main.resolve("app/build.gradle")
        queued.need()
        queued.gradle.awaitRun()
        script.writeText("// changed once\n")
        queued.need()
        queued.gradle.awaitRun()

        script.writeText("// changed twice\n")
        repeat(2) { queued.need() }
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(queued.gradle.stopped.get()).isEqualTo(2)
        assertThat(queued.gradle.runs.get()).isEqualTo(3)
        assertThat(queued.synced.models()).hasSize(1)
    }

    @Test
    fun `build requests wait through the replacement sync after cancellation`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()
        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        queued.need()
        queued.gradle.awaitRun()
        val settled = CompletableFuture.supplyAsync { queued.wirings.settle(queued.synced.worktree, SOURCE, Duration.ofMinutes(2)) }

        queued.gradle.finish()

        assertThat(settled.get()).isTrue()
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `measures sync time from the start using the clock`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        queued.now = START.plusSeconds(90)

        assertThat(queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.elapsed).isEqualTo(Duration.ofSeconds(90))
        queued.finishAll()
    }

    @Test
    fun `stopping Gradle also stops its child processes`(@TempDir directory: Path) {
        val child = directory.resolve("child")
        val stop = CompletableFuture<Unit>()
        val command = listOf("sh", "-c", "sleep 600 & echo $! > child.part; mv child.part child; wait")
        val exit =
            CompletableFuture.supplyAsync {
                GradleProcess.run(command, directory, directory.resolve("printed"), Duration.ofMinutes(10), stop)
            }
        await { child.exists() }
        val started = ProcessHandle.of(child.readText().trim().toLong()).get()

        stop.complete(Unit)

        assertThat(exit.get()).isEqualTo(TIMED_OUT)
        await { !started.isAlive }
    }
}
