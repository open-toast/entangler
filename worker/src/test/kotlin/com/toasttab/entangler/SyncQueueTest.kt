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

import com.github.benmanes.caffeine.cache.Scheduler
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.UNREAD_ONLINE
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Routed
import com.toasttab.entangler.workspace.SyncLog
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/A.kt"
private const val OTHER_SOURCE = "app/src/main/kotlin/B.kt"
private const val OUT = "-Dentangler.out="
private const val UNREAD_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "unread": {"compileKotlin": "$UNREAD_ONLINE"}, "sections": {}}"""
private const val FOLLOWED = " is followed by one without the network: "
private val QUIET = Duration.ofSeconds(2)
private val WITHIN = Duration.ofMinutes(25)

private val START = Instant.parse("2100-01-01T00:00:00Z")

private class Held : SyncRunner {
    private val begun = Semaphore(0)
    val runs = AtomicInteger()
    val stopped = AtomicInteger()
    val commands = CopyOnWriteArrayList<List<String>>()

    @Volatile
    var thrown: Throwable? = null

    @Volatile
    var untold: Throwable? = null

    @Volatile
    var fetches = false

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
        thrown?.let { throw it }
        CompletableFuture.anyOf(gate, stop).get()
        if (stop.isDone) {
            stopped.incrementAndGet()
        }
        val online = "--offline" !in command
        if (fetches && !online && runs.get() == 1) {
            output.writeText("No cached version of com.example:rules:1.0 available for offline mode.\n")
            return 1
        }
        val out = Path.of(command.first { it.startsWith(OUT) }.removePrefix(OUT))
        directory.resolve("reported").copyToRecursively(out, followLinks = false, overwrite = true)
        if (fetches && online) {
            out.resolve("%app.json").writeText(UNREAD_APP)
        }
        return 0
    }

    override fun report(build: Path): Routed? {
        untold?.let { throw it }
        return null
    }
}

private class Deferred : Scheduler {
    private val tasks = CopyOnWriteArrayList<Pair<Executor, Runnable>>()

    override fun schedule(executor: Executor, command: Runnable, delay: Long, unit: TimeUnit): Future<*> {
        if (Duration.of(delay, unit.toChronoUnit()) < WITHIN) {
            tasks += executor to command
        }
        return CompletableFuture.completedFuture(Unit)
    }

    fun runNext() {
        val (executor, command) = tasks.removeAt(0)
        executor.execute(command)
    }
}

private class Refusing : Scheduler {
    @Volatile
    var refusing = true

    override fun schedule(executor: Executor, command: Runnable, delay: Long, unit: TimeUnit): Future<*> {
        check(!refusing || Duration.of(delay, unit.toChronoUnit()) > QUIET) { "nothing can be scheduled" }
        return CompletableFuture.completedFuture(Unit)
    }
}

private class Unretrying : Scheduler {
    override fun schedule(executor: Executor, command: Runnable, delay: Long, unit: TimeUnit): Future<*> {
        val after = Duration.of(delay, unit.toChronoUnit())
        check(after <= QUIET || after >= WITHIN) { "no retry can be scheduled" }
        return CompletableFuture.completedFuture(Unit)
    }
}

private class Queued(
    directory: Path
) {
    val synced = SyncedRepository(directory)
    val gradle = Held()
    val log = CopyOnWriteArrayList<String>()

    @Volatile
    var now: Instant = START

    @Volatile
    var listed: () -> Unit = {}
    val wirings: Wirings

    init {
        synced.asked = { root, arguments ->
            gitOutput(root, arguments).also {
                if ("--others" !in arguments) {
                    listed()
                }
            }
        }
        wirings = synced.wirings(gradle, { now }, log::add)
    }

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

private class Fragile(
    directory: Path,
    private val quiet: Duration,
    later: Scheduler,
) {
    constructor(directory: Path) : this(directory, Duration.ZERO, Scheduler.disabledScheduler())

    val synced = SyncedRepository(directory)
    val gradle = Held()
    val log = CopyOnWriteArrayList<String>()

    @Volatile
    var unwritable: (String) -> Boolean = { false }

    @Volatile
    var gitless = false
    val gitFailures = AtomicInteger()

    @Volatile
    var heard: (String) -> Unit = {}

    @Volatile
    var listed: () -> Unit = {}

    @Volatile
    var timeless: () -> Boolean = { false }

    @Volatile
    var now: Instant = START

    @Volatile
    private var ahead: Duration = WITHIN
    val wirings: Wirings

    init {
        synced.quiet = quiet
        synced.stamped = { Instant.now().plus(ahead).plus(Duration.between(START, now)) }
        synced.asked = { root, arguments ->
            val syncs = Thread.currentThread().name == "sync"
            check(!syncs || (!gitless && gitFailures.getAndUpdate { maxOf(it - 1, 0) } == 0)) { "git cannot run" }
            gitOutput(root, arguments).also {
                if ("--others" !in arguments) {
                    listed()
                }
            }
        }
        wirings =
            synced.wirings(gradle, ::read, later) { line ->
                if (unwritable(line)) {
                    throw IOException("the log cannot be written")
                }
                log += line
                heard(line)
            }
    }

    private fun read(): Instant {
        check(!timeless()) { "the clock cannot be read" }
        return now
    }

    fun rewrite(content: String) {
        val script = synced.main.resolve("app/build.gradle")
        script.writeText(content)
        Files.setLastModifiedTime(script, FileTime.from(now.plusSeconds(1)))
        now = now.plusSeconds(2).plus(quiet)
    }

    fun unquiet() {
        Files.setLastModifiedTime(synced.main.resolve("app/build.gradle"), FileTime.from(START))
        ahead = Duration.ZERO
    }

    fun need() {
        wirings.need(synced.worktree, SOURCE)
    }

    fun waited(): Boolean {
        await { wirings.underWay() == 0 }
        wirings.settle(synced.worktree, SOURCE, Duration.ofMinutes(2))
        return wirings.settle(synced.worktree, SOURCE, Duration.ofMinutes(2)) || wirings.syncing(synced.worktree, SOURCE) != null
    }

    fun again() {
        unwritable = { false }
        gitless = false
        timeless = { false }
        gradle.thrown = null
        rewrite("// changed after the sync broke off\n")
        need()
        gradle.awaitRun()
        gradle.finish()
        await { wirings.underWay() == 0 }
    }
}

class SyncQueueTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    @Timeout(120)
    fun `queues the sync without exposing request logging failures to the caller`() {
        val fragile = Fragile(temporary)
        fragile.unwritable = { " asked for: " in it }

        val thrown = runCatching { fragile.need() }.exceptionOrNull()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(thrown).isNull()
        assertThat(waited).isFalse()
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `stops the sync and runs its replacement without exposing logging failures to the caller`() {
        val fragile = Fragile(temporary)
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        fragile.unwritable = { " is stopped: " in it }

        val thrown = runCatching { fragile.need() }.exceptionOrNull()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(thrown).isNull()
        assertThat(waited).isFalse()
        assertThat(fragile.gradle.stopped.get()).isEqualTo(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `skips a repeat sync without exposing logging failures to the caller`() {
        val fragile = Fragile(temporary)
        val extra = "app/src/extra/kotlin/E.kt"
        fragile.synced.report(
            fragile.synced.main,
            """{"path": ":", "dir": "", "script": "build.gradle"}""",
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sets": ["main"]}""",
            emptyMap()
        )
        fragile.synced.main.resolve(extra).createParentDirectories().writeText("class E\n")
        fragile.wirings.need(fragile.synced.worktree, extra)
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        await { fragile.wirings.underWay() == 0 }
        fragile.now = START.plusSeconds(600)
        fragile.unwritable = { " is not asked for " in it }

        val thrown = runCatching { fragile.wirings.need(fragile.synced.worktree, extra) }.exceptionOrNull()

        assertThat(thrown).isNull()
        assertThat(fragile.wirings.underWay()).isEqualTo(0)
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
    }

    @Test
    @Timeout(120)
    fun `reports failure, releases waiters and allows retry if the clock fails while handling a sync error`() {
        val fragile = Fragile(temporary)
        fragile.gradle.thrown = LinkageError("no such class")
        fragile.timeless = { fragile.gradle.runs.get() > 0 && Thread.currentThread().name == "sync" }

        fragile.need()
        fragile.gradle.awaitRun()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.LinkageError: no such class")
        assertThat(fragile.log.single { "broke off" in it })
            .endsWith(
                ".: broke off: java.lang.LinkageError: no such class, and what is kept of it could not be settled: " +
                    "java.lang.IllegalStateException: the clock cannot be read"
            )
        assertThat(fragile.synced.synced.first().outcome).isEqualTo("failed")
        assertThat(fragile.synced.synced.first().failure).isEqualTo("java.lang.LinkageError: no such class")
        assertThat(fragile.synced.synced.first().started).isEqualTo("$START")
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `failed completion logging fails the sync, releases waiters and allows a retry`() {
        val fragile = Fragile(temporary)
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.unwritable = { it.startsWith("sync of ") }

        fragile.gradle.finish()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.io.IOException: the log cannot be written")
        assertThat(failed.retried).isTrue()
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.failed()).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `a Gradle error fails the sync, releases waiters and allows a retry after backoff`() {
        val fragile = Fragile(temporary)
        fragile.gradle.thrown = LinkageError("no such class")

        fragile.need()
        fragile.gradle.awaitRun()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed(fragile.synced.worktree, SOURCE)
        fragile.gradle.thrown = null
        fragile.need()
        val rested = fragile.wirings.underWay()
        fragile.now = failed!!.next
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        await { fragile.wirings.underWay() == 0 }

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.LinkageError: no such class")
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.LinkageError: no such class")
        assertThat(rested).isEqualTo(0)
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `git failure before sync clears the pending request, releases waiters and allows a retry`() {
        val fragile = Fragile(temporary)
        fragile.gitless = true

        fragile.need()
        val waited = fragile.waited()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: git cannot run")
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `clears pending sync, reports failure and frees waiters for retry if cleanup fails before sync`() {
        val fragile = Fragile(temporary)
        fragile.gitless = true
        fragile.timeless = { Thread.currentThread().name == "sync" }

        fragile.need()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.IllegalStateException: git cannot run")
        assertThat(fragile.log.single { "broke off" in it })
            .endsWith(
                ".: broke off: java.lang.IllegalStateException: git cannot run, and what is kept of it could not be settled: " +
                    "java.lang.IllegalStateException: the clock cannot be read"
            )
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `runs the queued sync even if logging the stopped sync's completion fails`() {
        val fragile = Fragile(temporary)
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.rewrite("// changed while the sync ran\n")
        fragile.unwritable = { it.startsWith("sync of ") && " nothing was stored in " in it }

        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(waited).isFalse()
        assertThat(fragile.gradle.stopped.get()).isEqualTo(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.log.filter { "broke off" in it }).hasSize(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `runs the replacement sync even if logging its request fails after the previous sync stops`() {
        val fragile = Fragile(temporary)
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.rewrite("// changed while the sync ran\n")
        fragile.unwritable = { " asked for: " in it }

        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(waited).isFalse()
        assertThat(fragile.gradle.stopped.get()).isEqualTo(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.log.filter { "broke off" in it }).isEmpty()
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `git failure during the quiet period cancels the wait, releases waiters and allows a new sync`() {
        val later = Deferred()
        val fragile = Fragile(temporary, QUIET, later)
        fragile.unquiet()
        fragile.need()
        val begun = fragile.gradle.runs.get()
        fragile.gitless = true

        later.runNext()
        val waited = fragile.waited()
        fragile.again()

        assertThat(begun).isEqualTo(0)
        assertThat(waited).isFalse()
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: git cannot run")
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `git failure on an early start for a waiter releases waiters and allows a new sync`() {
        val fragile = Fragile(temporary, QUIET, Deferred())
        fragile.unquiet()
        fragile.need()
        val begun = fragile.gradle.runs.get()
        fragile.gitless = true

        fragile.wirings.settle(fragile.synced.worktree, SOURCE, Duration.ofMinutes(2))
        val waited = fragile.waited()
        fragile.again()

        assertThat(begun).isEqualTo(0)
        assertThat(waited).isFalse()
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: git cannot run")
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `a quiet period scheduling failure releases waiters and allows retries without throwing to the caller`() {
        val later = Refusing()
        val fragile = Fragile(temporary, QUIET, later)
        fragile.unquiet()

        val thrown = runCatching { fragile.need() }.exceptionOrNull()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        later.refusing = false
        fragile.again()

        assertThat(thrown).isNull()
        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.IllegalStateException: nothing can be scheduled")
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: nothing can be scheduled")
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `logs failed cleanup after a quiet period abort, cancels the wait, releases waiters and allows retries`() {
        val later = Deferred()
        val fragile = Fragile(temporary, QUIET, later)
        fragile.unquiet()
        fragile.need()
        fragile.timeless = { Thread.currentThread().name == "sync" }

        later.runNext()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.IllegalStateException: the clock cannot be read")
        assertThat(fragile.log.single { "broke off" in it })
            .endsWith(
                ".: broke off: java.lang.IllegalStateException: the clock cannot be read, and what is kept of it could not be " +
                    "settled: java.lang.IllegalStateException: the clock cannot be read"
            )
        assertThat(fragile.gradle.runs.get()).isEqualTo(1)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `runs offline after an online sync if a repeated file request no longer needs a sync`() {
        val fragile = Fragile(temporary)
        fragile.gradle.fetches = true
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        fragile.need()

        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        val offline = "--offline" in fragile.gradle.commands.last()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(offline).isTrue()
        assertThat(waited).isFalse()
        assertThat(fragile.log.filter { FOLLOWED in it }).hasSize(1)
        assertThat(fragile.log.filter { " asked for: " in it }).hasSize(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(3)
    }

    @Test
    @Timeout(120)
    fun `failure to log a skipped queued sync fails it, releases waiters and allows a new sync`() {
        val later = Deferred()
        val fragile = Fragile(temporary, QUIET, later)
        val script = fragile.synced.main.resolve("app/build.gradle")
        val before = script.readText()
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        await { fragile.wirings.underWay() == 0 }
        script.writeText("// changed\n")
        fragile.unquiet()
        fragile.need()
        script.writeText(before)
        fragile.unquiet()
        fragile.unwritable = { " not run, " in it }
        fragile.now = START.plus(QUIET)

        later.runNext()
        await { fragile.wirings.failed().isNotEmpty() }
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.io.IOException: the log cannot be written")
        assertThat(fragile.log.filter { "broke off" in it }).hasSize(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.failed()).isEmpty()
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `runs the offline follow-up even if logging it fails and releases waiters when it ends`() {
        val fragile = Fragile(temporary)
        fragile.gradle.fetches = true
        fragile.unwritable = { FOLLOWED in it }
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        fragile.gradle.awaitRun()

        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        val offline = "--offline" in fragile.gradle.commands.last()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(offline).isTrue()
        assertThat(waited).isFalse()
        assertThat(fragile.log.filter { "broke off" in it }).isEmpty()
        assertThat(fragile.gradle.runs.get()).isEqualTo(3)
        assertThat(fragile.wirings.failed()).isEmpty()
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `an offline Gradle error fails the sync, releases waiters and lets the next request retry`() {
        val fragile = Fragile(temporary)
        fragile.gradle.fetches = true
        fragile.heard = { line ->
            if (FOLLOWED in line) {
                fragile.gradle.thrown = LinkageError("no such class")
            }
        }
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        fragile.gradle.awaitRun()

        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed()
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.single().why).isEqualTo("java.lang.LinkageError: no such class")
        assertThat(failed.single().told)
            .isEqualTo(
                "failed at 2100-01-01T00:00:00Z (java.lang.LinkageError: no such class) and is tried again for a file of the build " +
                    "changed or checked after 2100-01-01T00:01:00Z, or sooner when a build script changes"
            )
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.LinkageError: no such class")
        assertThat(fragile.gradle.runs.get()).isEqualTo(4)
        assertThat(fragile.wirings.failed()).isEmpty()
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `git failure before an offline sync releases waiters and lets the queued sync run`() {
        val fragile = Fragile(temporary)
        val other = linkedTo(temporary.resolve("other"), fragile.synced.main)
        fragile.synced.report(other.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        fragile.gradle.fetches = true
        fragile.heard = { line ->
            if (line.startsWith("sync of ${other.root} .: 2 projects in ")) {
                fragile.gitFailures.set(1)
            }
        }
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        fragile.wirings.need(other, SOURCE)
        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        fragile.rewrite("// changed while the sync without the network waited\n")
        fragile.need()

        fragile.gradle.finish()
        fragile.gradle.awaitRun()
        val failed = fragile.wirings.failed()
        fragile.gradle.finish()
        val waited = fragile.waited()

        assertThat(waited).isFalse()
        assertThat(failed).isEmpty()
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: git cannot run")
        assertThat(fragile.log.filter { FOLLOWED in it }).hasSize(1)
        assertThat(fragile.gradle.runs.get()).isEqualTo(4)
        assertThat(fragile.wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `logs a command sync with its own trigger after an aborted sync`() {
        val fragile = Fragile(temporary)
        fragile.need()
        fragile.gradle.awaitRun()
        fragile.unwritable = { it.startsWith("sync of ") }
        fragile.gradle.finish()
        val waited = fragile.waited()
        fragile.unwritable = { false }

        val commanded = CompletableFuture.supplyAsync { fragile.wirings.sync(fragile.synced.worktree) }
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        commanded.get()

        assertThat(waited).isFalse()
        assertThat(fragile.synced.synced.map { it.trigger to it.queueSeconds })
            .containsExactly("its build logic has no synced model" to 0.0, "the sync command asked for it" to 0.0)
            .inOrder()
    }

    @Test
    @Timeout(120)
    fun `a failed start leaves the same build's queued sync ahead of later requests`() {
        val fragile = Fragile(temporary)
        val main = fragile.synced.worktree
        val other = linkedTo(temporary.resolve("other"), fragile.synced.main)
        val third = linkedTo(temporary.resolve("third"), fragile.synced.main)
        fragile.synced.report(other.root, "9.5.1")
        fragile.synced.report(third.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        third.root.resolve("settings.gradle").writeText("include ':app'\n// a third build logic\n")
        fragile.wirings.need(other, SOURCE)
        fragile.gradle.awaitRun()
        val listed = CountDownLatch(1)
        fragile.listed = listed::countDown
        val commanded = Thread { fragile.wirings.sync(main) }
        commanded.start()
        listed.await()
        while (commanded.state != Thread.State.WAITING) {
            Thread.onSpinWait()
        }
        val asker = Thread.currentThread()
        val armed = AtomicBoolean()
        fragile.heard = { line -> armed.set(line.startsWith("sync of ${main.root} . asked for: ")) }
        fragile.timeless = { Thread.currentThread() === asker && armed.getAndSet(false) }

        fragile.need()
        fragile.wirings.need(third, SOURCE)
        val behind = fragile.wirings.syncing(third, SOURCE)!!.held
        repeat(2) {
            fragile.gradle.finish()
            fragile.gradle.awaitRun()
        }
        fragile.gradle.finish()
        commanded.join()
        await { fragile.wirings.underWay() == 0 }

        assertThat(fragile.log.single { "broke off" in it })
            .isEqualTo("sync of ${main.root} .: broke off: java.lang.IllegalStateException: the clock cannot be read")
        assertThat(behind).isEqualTo("begins after the sync of ${other.root} ., which has run for 0 s, and after 1 more asked for before it")
    }

    @Test
    @Timeout(120)
    fun `a failed log write still saves the model and the next entry reports the missing one`() {
        val synced = SyncedRepository(temporary)
        val gradle = Held()
        val unwritable = AtomicBoolean(true)
        val journal =
            object : Journal(synced.home.logs, "syncs") {
                override fun append(line: String) {
                    if (unwritable.get()) {
                        throw IOException("the sync log cannot be written")
                    }
                    super.append(line)
                }
            }
        synced.logged = SyncLog(journal) { START }::line
        val wirings = synced.wirings(gradle, { START }) {}

        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()
        gradle.finish()
        await { wirings.underWay() == 0 }
        val failed = wirings.failed()
        val outdated = wirings.outdated(synced.worktree, SOURCE)
        unwritable.set(false)
        synced.main.resolve("app/build.gradle").writeText("// changed after the sync\n")
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()
        gradle.finish()
        await { wirings.underWay() == 0 }
        val lines = journal.file.readLines()

        assertThat(failed).isEmpty()
        assertThat(outdated).isEmpty()
        assertThat(lines).hasSize(2)
        assertThat(lines.first())
            .isEqualTo("""{"unwritten":1,"since":"$START","why":"java.io.IOException: the sync log cannot be written"}""")
        assertThat(lines.last()).contains(""""outcome":"stored"""")
    }

    @Test
    @Timeout(120)
    fun `logs the failure, exception and original trigger when a sync aborts`() {
        val fragile = Fragile(temporary)
        val reason = fragile.wirings.outdated(fragile.synced.worktree, SOURCE).single().second
        fragile.gradle.thrown = LinkageError("no such class")

        fragile.need()
        fragile.gradle.awaitRun()
        val waited = fragile.waited()
        val entry = fragile.synced.synced.single()

        assertThat(waited).isFalse()
        assertThat(entry.outcome).isEqualTo("failed")
        assertThat(entry.failure).isEqualTo("java.lang.LinkageError: no such class")
        assertThat(entry.trigger).isEqualTo(reason)
        assertThat(entry.triggerPath).isEqualTo(SOURCE)
        assertThat(entry.checkout).isEqualTo("${fragile.synced.main}")
        assertThat(entry.started).isEqualTo("$START")
    }

    @Test
    @Timeout(120)
    fun `logs the failure and trigger when a sync fails before it starts`() {
        val fragile = Fragile(temporary)
        val reason = fragile.wirings.outdated(fragile.synced.worktree, SOURCE).single().second
        fragile.gitless = true

        fragile.need()
        val waited = fragile.waited()
        val entry = fragile.synced.synced.single()

        assertThat(waited).isFalse()
        assertThat(entry.outcome).isEqualTo("failed")
        assertThat(entry.failure).isEqualTo("java.lang.IllegalStateException: git cannot run")
        assertThat(entry.trigger).isEqualTo(reason)
        assertThat(entry.triggerPath).isEqualTo(SOURCE)
    }

    @Test
    @Timeout(120)
    fun `keeps just the original log entry if scheduling a sync retry fails`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings(GradleProcess, { START }, Unretrying()) {}
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        wirings.need(synced.worktree, SOURCE)
        await { wirings.failed().isNotEmpty() && wirings.underWay() == 0 }
        val failed = wirings.failed().single()

        assertThat(failed.why).isEqualTo("java.lang.IllegalStateException: no retry can be scheduled")
        assertThat(synced.synced.map { it.outcome to it.failure }).containsExactly("failed" to "A problem occurred configuring project ':app'.")
    }

    @Test
    @Timeout(120)
    fun `logs command and file triggers separately when a command sync arrives while a file sync waits`() {
        val later = Deferred()
        val fragile = Fragile(temporary, QUIET, later)
        fragile.unquiet()
        val reason = fragile.wirings.outdated(fragile.synced.worktree, SOURCE).single().second
        fragile.need()

        val commanded = CompletableFuture.supplyAsync { fragile.wirings.sync(fragile.synced.worktree) }
        fragile.gradle.awaitRun()
        fragile.gradle.finish()
        commanded.get()
        fragile.now = START.plus(QUIET)
        later.runNext()
        await { fragile.wirings.underWay() == 0 }

        assertThat(fragile.synced.synced.map { Triple(it.trigger, it.triggerPath, it.outcome) })
            .containsExactly(Triple("the sync command asked for it", null, "stored"), Triple(reason, SOURCE, "unneeded"))
            .inOrder()
    }

    @Test
    @Timeout(120)
    fun `failure to report the route fails the sync, releases waiters and allows a new sync`() {
        val fragile = Fragile(temporary)
        fragile.gradle.untold = IllegalStateException("no route is known")
        fragile.need()
        fragile.gradle.awaitRun()

        fragile.gradle.finish()
        val waited = fragile.waited()
        val failed = fragile.wirings.failed().single()
        fragile.gradle.untold = null
        fragile.again()

        assertThat(waited).isFalse()
        assertThat(failed.why).isEqualTo("java.lang.IllegalStateException: no route is known")
        assertThat(fragile.log.single { "broke off" in it }).endsWith(".: broke off: java.lang.IllegalStateException: no route is known")
        assertThat(fragile.gradle.runs.get()).isEqualTo(2)
        assertThat(fragile.wirings.failed()).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `keeps scan and logging failures from reaching the watcher and scans again on the next change`() {
        val fragile = Fragile(temporary)
        val watching = FakeWatching()
        val blind = AtomicBoolean()
        fragile.synced.watching = watching
        fragile.synced.asked = { root, arguments ->
            check(!blind.get()) { "git cannot run" }
            gitOutput(root, arguments)
        }
        val wirings =
            fragile.synced.wirings(GradleProcess, {
                START
            }) { line -> check(!fragile.unwritable(line)) { "the log cannot be written" } }
        wirings.sync(fragile.synced.worktree)
        wirings.need(fragile.synced.worktree, SOURCE)
        val watch = watching.watches.single { fragile.synced.main in it.directories }
        val script = fragile.synced.main.resolve("build.gradle")
        script.writeText("// changed once\n")
        fragile.unwritable = { true }
        blind.set(true)

        val thrown = runCatching { watch.changed(script) }.exceptionOrNull()
        fragile.unwritable = { false }
        blind.set(false)
        script.writeText("// changed twice\n")
        watch.changed(script)
        wirings.settle(fragile.synced.worktree, SOURCE, Duration.ofMinutes(2))

        assertThat(thrown).isNull()
        assertThat(fragile.synced.runs(fragile.synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `scans the next change even if an error interrupted the last scan`() {
        val fragile = Fragile(temporary)
        val watching = FakeWatching()
        val broken = AtomicBoolean()
        fragile.synced.watching = watching
        fragile.synced.asked = { root, arguments ->
            if (broken.get()) {
                throw LinkageError("no such class")
            }
            gitOutput(root, arguments)
        }
        val wirings = fragile.synced.wirings(GradleProcess, { START }) {}
        wirings.sync(fragile.synced.worktree)
        wirings.need(fragile.synced.worktree, SOURCE)
        val watch = watching.watches.single { fragile.synced.main in it.directories }
        val script = fragile.synced.main.resolve("build.gradle")
        script.writeText("// changed once\n")
        broken.set(true)

        val thrown = runCatching { watch.changed(script) }.exceptionOrNull()
        broken.set(false)
        script.writeText("// changed twice\n")
        watch.changed(script)
        wirings.settle(fragile.synced.worktree, SOURCE, Duration.ofMinutes(2))

        assertThat(thrown).isInstanceOf(LinkageError::class.java)
        assertThat(fragile.synced.runs(fragile.synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(fragile.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `sync runs Gradle quietly without the build cache or a build scan`() {
        val queued = Queued(temporary)
        queued.need()
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(queued.gradle.commands.first()).containsAtLeast("--no-build-cache", "--no-scan", "--console=plain", "-q")
    }

    @Test
    fun `a sync keeps the same identity from the queue through execution`() {
        val queued = Queued(temporary)
        val other = linkedTo(temporary.resolve("other"), queued.synced.main)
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
        val queued = Queued(temporary)
        val main = queued.synced.worktree
        val other = linkedTo(temporary.resolve("other"), queued.synced.main)
        val third = linkedTo(temporary.resolve("third"), queued.synced.main)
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
    fun `counts a queued sync command ahead of a later sync request`() {
        val queued = Queued(temporary)
        val main = queued.synced.worktree
        val other = linkedTo(temporary.resolve("other"), queued.synced.main)
        val third = linkedTo(temporary.resolve("third"), queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.synced.report(third.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        third.root.resolve("settings.gradle").writeText("include ':app'\n// a third build logic\n")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        queued.now = START.plusSeconds(40)
        val listed = CountDownLatch(1)
        queued.listed = listed::countDown
        val commanded = Thread { queued.wirings.sync(main) }.also { it.start() }
        listed.await()
        while (commanded.state != Thread.State.WAITING) {
            Thread.onSpinWait()
        }

        queued.wirings.need(third, SOURCE)
        val behind = queued.wirings.syncing(third, SOURCE)!!.held
        queued.gradle.finish()
        queued.gradle.awaitRun()
        val next = queued.wirings.syncing(third, SOURCE)!!.held
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.finishAll()
        commanded.join()

        assertThat(behind).isEqualTo("begins after the sync of ${other.root} ., which has run for 40 s, and after 1 more asked for before it")
        assertThat(next).isEqualTo("begins after the sync of ${main.root} ., which has run for 0 s")
        assertThat(queued.wirings.syncing(third, SOURCE)).isNull()
    }

    @Test
    fun `never repeats a successful sync for an unresolved reason until sync inputs change`() {
        val queued = Queued(temporary)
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
        queued.now = START.plusSeconds(7200)
        queued.need(extra)
        val resting = queued.wirings.underWay()
        val asked = queued.asked()
        val told = queued.wirings.standing(queued.synced.worktree, extra)
        val elsewhere = queued.wirings.standing(queued.synced.worktree, SOURCE)
        queued.synced.main.resolve("app/build.gradle").writeText("// changed after the sync\n")
        val changed = queued.wirings.standing(queued.synced.worktree, extra)
        queued.need(extra)
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(standing).containsExactly("app/src/extra was added since it was synced")
        assertThat(resting).isEqualTo(0)
        assertThat(asked).isEqualTo(1)
        assertThat(told)
            .isEqualTo(
                "app/src/extra was added since it was synced, which the sync asked for at 2100-01-01T00:00:00Z left as it is, so " +
                    "none is asked for until what a sync reads for it changes"
            )
        assertThat(elsewhere).isNull()
        assertThat(changed).isNull()
        assertThat(queued.asked()).isEqualTo(2)
        assertThat(queued.log.filter { " is not asked for " in it })
            .containsExactly(
                "sync of ${queued.synced.main} . is not asked for again: app/src/extra was added since it was synced, which the " +
                    "sync asked for at 2100-01-01T00:00:00Z left as it is, so none is asked for until what a sync reads for it changes"
            )
    }

    @Test
    fun `after restart an unresolved reason from a successful sync triggers no retry until sync inputs change`() {
        val queued = Queued(temporary)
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
        val model = queued.synced.models().single()
        val before = model.resolveSibling("${model.name.removeSuffix(".json")}.standing").exists()
        queued.now = START.plusSeconds(7200)
        val later = queued.synced.wirings(queued.gradle, { queued.now }, queued.log::add)

        later.need(queued.synced.worktree, extra)
        val resting = later.underWay()
        val asked = queued.asked()
        val told = later.standing(queued.synced.worktree, extra)
        val elsewhere = later.standing(queued.synced.worktree, SOURCE)
        queued.synced.main.resolve("app/build.gradle").writeText("// changed after the sync\n")
        val changed = later.standing(queued.synced.worktree, extra)
        later.need(queued.synced.worktree, extra)
        queued.gradle.awaitRun()
        queued.gradle.finish()
        await { later.underWay() == 0 }

        assertThat(before).isTrue()
        assertThat(resting).isEqualTo(0)
        assertThat(asked).isEqualTo(1)
        assertThat(told)
            .isEqualTo(
                "app/src/extra was added since it was synced, which the sync asked for at 2100-01-01T00:00:00Z left as it is, so " +
                    "none is asked for until what a sync reads for it changes"
            )
        assertThat(elsewhere).isNull()
        assertThat(changed).isNull()
        assertThat(queued.asked()).isEqualTo(2)
    }

    @Test
    fun `deleting the stored model also clears unresolved sync reasons`() {
        val queued = Queued(temporary)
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
        val model = queued.synced.models().single()
        val kept = model.resolveSibling("${model.name.removeSuffix(".json")}.standing")
        val before = kept.exists()

        queued.synced.main.resolve("build.gradle").writeText("// other build logic\n")
        queued.need(extra)
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(before).isTrue()
        assertThat(queued.synced.models()).doesNotContain(model)
        assertThat(kept.exists()).isFalse()
    }

    @Test
    fun `a new worker retries the sync if it cannot read the saved unresolved reason`() {
        val queued = Queued(temporary)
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
        val model = queued.synced.models().single()
        model.resolveSibling("${model.name.removeSuffix(".json")}.standing").writeText("not what a worker stores")
        val later = queued.synced.wirings(queued.gradle, { queued.now }, queued.log::add)

        val told = later.standing(queued.synced.worktree, extra)
        later.need(queued.synced.worktree, extra)
        queued.gradle.awaitRun()
        queued.gradle.finish()
        await { later.underWay() == 0 }

        assertThat(told).isNull()
        assertThat(queued.asked()).isEqualTo(2)
    }

    @Test
    fun `retries a previous worker's sync trigger after another sync replaces the model`() {
        val queued = Queued(temporary)
        val extra = "app/src/extra/kotlin/E.kt"
        val report = { sets: String ->
            queued.synced.report(
                queued.synced.main,
                """{"path": ":", "dir": "", "script": "build.gradle"}""",
                """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sets": [$sets]}""",
                emptyMap()
            )
        }
        report(""""main"""")
        queued.synced.main.resolve(extra).createParentDirectories().writeText("class E\n")
        queued.need(extra)
        queued.gradle.awaitRun()
        queued.finishAll()
        listOf(""""main", "extra"""", """"main"""").forEach { sets ->
            report(sets)
            val forced = CompletableFuture.supplyAsync { queued.wirings.sync(queued.synced.worktree) }
            queued.gradle.awaitRun()
            queued.finishAll()
            forced.join()
        }
        val model = queued.synced.models().single()
        val kept = model.resolveSibling("${model.name.removeSuffix(".json")}.standing").exists()
        val asked = queued.asked()
        val later = queued.synced.wirings(queued.gradle, { queued.now }, queued.log::add)

        assertThat(kept).isTrue()
        assertThat(later.standing(queued.synced.worktree, extra)).isNull()
        later.need(queued.synced.worktree, extra)
        queued.gradle.awaitRun()
        queued.gradle.finish()
        await { later.underWay() == 0 }

        assertThat(queued.asked()).isEqualTo(asked + 1)
    }

    @Test
    fun `syncs immediately for a new reason even if the last successful sync had the same inputs`() {
        val queued = Queued(temporary)
        queued.synced.report(
            queued.synced.main,
            """{"path": ":", "dir": "", "script": "build.gradle"}""",
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": ["app/build/model/debug"]}}""",
            emptyMap()
        )
        queued.need()
        queued.gradle.awaitRun()
        queued.finishAll()
        val settled = queued.wirings.outdated(queued.synced.worktree, SOURCE)
        val marker = queued.synced.main.resolve("app/build/model/debug/module.xml").createParentDirectories()
        marker.writeText("<module/>\n")
        Files.setLastModifiedTime(marker, FileTime.from(START.plusSeconds(100)))
        Files.setLastModifiedTime(queued.synced.main.resolve("app/build.gradle"), FileTime.from(START.plusSeconds(200)))
        val arisen = queued.wirings.outdated(queued.synced.worktree, SOURCE).map { it.second }
        queued.now = START.plusSeconds(600)

        queued.need()
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(settled).isEmpty()
        assertThat(arisen).containsExactly("app/build.gradle was written again after a build made its lint model")
        assertThat(queued.asked()).isEqualTo(2)
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
        assertThat(queued.wirings.standing(queued.synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `ignores duplicate requests while a sync is queued`() {
        val queued = Queued(temporary)
        val other = linkedTo(temporary.resolve("other"), queued.synced.main)
        queued.synced.main.resolve("app/build.gradle").writeText("// app, as the other checkout does not have it\n")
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
        val queued = Queued(temporary)
        val other = linkedTo(temporary.resolve("other"), queued.synced.main)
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
        val queued = Queued(temporary)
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
        val queued = Queued(temporary)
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
        assertThat(queued.synced.synced.map { it.outcome }).containsExactly("stopped", "stored").inOrder()
        assertThat(queued.synced.synced.map { it.triggerPath }).containsExactly(SOURCE, SOURCE)
        assertThat(queued.synced.synced.first().failure).isNull()
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `keeps the build marked as syncing between a stopped sync and its replacement without blocking on git`() {
        val synced = SyncedRepository(temporary)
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
        try {
            asking.join()
        } finally {
            release.countDown()
        }
        val outdated = wirings.outdated(synced.worktree, SOURCE)
        gradle.awaitRun()
        gradle.finish()
        wirings.settle(synced.worktree, SOURCE, Duration.ofMinutes(2))

        assertThat(outdated).isNotEmpty()
        assertThat(between).isNotNull()
        assertThat(gradle.stopped.get()).isEqualTo(1)
    }

    @Test
    @Timeout(120)
    fun `a script edit in any module stops sync and retries the original file without a new request`() {
        val synced = SyncedRepository(temporary)
        val gradle = Held()
        val log = CopyOnWriteArrayList<String>()
        synced.main.resolve("lib").createDirectories()
        synced.main.resolve("lib/build.gradle").writeText("// lib\n")
        synced.git("add", "-A")
        synced.git("commit", "-q", "-m", "lib")
        synced.quiet = QUIET
        synced.stamped = { Instant.now().plus(WITHIN) }
        val wirings = synced.wirings(gradle, { START }, log::add)
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()

        synced.main.resolve("lib/build.gradle").writeText("// lib, changed while the sync ran\n")
        gradle.awaitRun()
        val stopped = gradle.stopped.get()
        gradle.finish()
        await { wirings.underWay() == 0 }

        assertThat(stopped).isEqualTo(1)
        assertThat(log.single { " is stopped: " in it })
            .isEqualTo(
                "sync of ${synced.main} . is stopped: lib/build.gradle was changed while it ran: the file system says of it " +
                    "another size, another time of last modification, another time of last change"
            )
        assertThat(synced.synced.map { it.outcome to it.triggerPath }).containsExactly("stopped" to SOURCE, "stored" to SOURCE).inOrder()
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    @Timeout(120)
    fun `changing only script permissions stops sync and logs the change in ctime`() {
        val synced = SyncedRepository(temporary)
        val gradle = Held()
        val log = CopyOnWriteArrayList<String>()
        val script = synced.main.resolve("app/build.gradle")
        synced.quiet = QUIET
        synced.stamped = { Instant.now().plus(WITHIN) }
        val wirings = synced.wirings(gradle, { START }, log::add)
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()

        Files.setPosixFilePermissions(script, Files.getPosixFilePermissions(script) + PosixFilePermission.OWNER_EXECUTE)
        gradle.awaitRun()
        val stopped = gradle.stopped.get()
        gradle.finish()
        await { wirings.underWay() == 0 }

        assertThat(stopped).isEqualTo(1)
        assertThat(log.single { " is stopped: " in it })
            .isEqualTo(
                "sync of ${synced.main} . is stopped: app/build.gradle was changed while it ran: the file system says of it " +
                    "another time of last change"
            )
        assertThat(synced.synced.map { it.outcome }).containsExactly("stopped", "stored").inOrder()
    }

    @Test
    @Timeout(120)
    fun `stops sync without a new request when an input unverified at startup changes`() {
        val synced = SyncedRepository(temporary)
        val gradle = Held()
        val catalog = synced.main.resolve("gradle/libs.versions.toml")
        Files.setLastModifiedTime(catalog, Files.getLastModifiedTime(catalog))
        synced.quiet = QUIET
        synced.stamped = { (Files.getAttribute(catalog, "unix:ctime") as FileTime).toInstant().plus(QUIET) }
        val wirings = synced.wirings(gradle, { START }) {}
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()

        Files.setLastModifiedTime(catalog, FileTime.from(START.plusSeconds(1)))
        gradle.awaitRun()
        val stopped = gradle.stopped.get()
        gradle.finish()
        await { wirings.underWay() == 0 }

        assertThat(stopped).isEqualTo(1)
        assertThat(synced.synced.map { it.outcome }).containsExactly("stopped", "stored").inOrder()
    }

    @Test
    fun `editing a version catalog or build logic file cancels the running sync`() {
        for ((index, written) in listOf("gradle/libs.versions.toml", "build.gradle").withIndex()) {
            val queued = Queued(temporary.resolve("$index"))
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
    @Timeout(120)
    fun `requesting a file again stops the sync if a replacement catalog predates the sync`() {
        val synced = SyncedRepository(temporary)
        val gradle = Held()
        val log = CopyOnWriteArrayList<String>()
        val catalog = synced.main.resolve("gradle/libs.versions.toml")
        synced.stamped = { Instant.now().plus(WITHIN) }
        val wirings = synced.wirings(gradle, { START }, log::add)
        wirings.need(synced.worktree, SOURCE)
        gradle.awaitRun()

        catalog.writeText(catalog.readText() + "# replaced while the sync ran\n")
        Files.setLastModifiedTime(catalog, FileTime.from(Instant.EPOCH))
        wirings.need(synced.worktree, SOURCE)
        val stops = log.count { " is stopped: " in it }
        gradle.finish()
        await { wirings.underWay() == 0 || gradle.runs.get() == 2 }
        gradle.finish()
        await { wirings.underWay() == 0 }

        assertThat(stops).isEqualTo(1)
        assertThat(synced.synced.first().outcome).isEqualTo("stopped")
    }

    @Test
    fun `cancelling the replacement sync starts one more sync`() {
        val queued = Queued(temporary)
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
        val queued = Queued(temporary)
        queued.need()
        queued.gradle.awaitRun()
        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        queued.need()
        queued.gradle.awaitRun()
        queued.wirings.outdated(queued.synced.worktree, SOURCE)
        val settled = AtomicBoolean()
        val waiter = Thread { settled.set(queued.wirings.settle(queued.synced.worktree, SOURCE, Duration.ofMinutes(2))) }
        waiter.start()
        while (waiter.state != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait()
        }

        queued.gradle.finish()
        waiter.join()

        assertThat(settled.get()).isTrue()
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `measures sync time from the start using the clock`() {
        val queued = Queued(temporary)
        queued.need()
        queued.gradle.awaitRun()

        queued.now = START.plusSeconds(90)

        assertThat(queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.elapsed).isEqualTo(Duration.ofSeconds(90))
        queued.finishAll()
    }

    @Test
    fun `stopping Gradle also stops its child processes`() {
        val child = temporary.resolve("child")
        val stop = CompletableFuture<Unit>()
        val command = listOf("sh", "-c", "sleep 600 & echo $! > child.part; mv child.part child; wait")
        val exit =
            CompletableFuture.supplyAsync {
                GradleProcess.run(command, temporary, temporary.resolve("printed"), Duration.ofMinutes(10), stop)
            }
        await { child.exists() }
        val started = ProcessHandle.of(child.readText().trim().toLong()).get()

        stop.complete(Unit)

        assertThat(exit.get()).isEqualTo(TIMED_OUT)
        await { !started.isAlive }
    }
}
