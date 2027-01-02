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
import com.toasttab.entangler.analyzer.api.UNREAD_ONLINE
import com.toasttab.entangler.analyzer.detekt.detekt
import com.toasttab.entangler.analyzer.spotless.state
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Routed
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import com.github.benmanes.caffeine.cache.Scheduler as CacheScheduler
import com.toasttab.entangler.analyzer.api.sha256 as apiSha256

private const val FETCHED_LIB = "/cache/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a1b/spotless-lib-4.12.0.jar"
private const val SOURCE = "app/src/main/kotlin/A.kt"

private val BUILDS_ASKED = listOf("ls-files", "--")

private const val LOGIC_ASKERS = 8
private val DROPPED_AFTER = Duration.ofMinutes(25)
private const val CONFIGURING = "A problem occurred configuring project ':app'.\n> Not allowed here"
private const val LOCKED = "Timeout waiting to lock build logic queue. It is currently in use by another process.\nOwner PID: 1"

private class Later : CacheScheduler {
    val delays = CopyOnWriteArrayList<Duration>()
    private val tasks = CopyOnWriteArrayList<Runnable>()

    override fun schedule(executor: Executor, command: Runnable, delay: Long, unit: TimeUnit): Future<*> {
        val after = Duration.of(delay, unit.toChronoUnit())
        if (after < DROPPED_AFTER) {
            delays += after
            tasks += command
        }
        return CompletableFuture.completedFuture(Unit)
    }

    fun runNext() {
        tasks.removeAt(0).run()
    }
}
private val SYNC_LIMIT = Duration.ofMinutes(2)

private val SETTLED = Duration.ofMinutes(1)
private val QUIET = Duration.ofSeconds(2)

private class Following(
    directory: Path,
    fetched: Boolean
) {
    val synced = SyncedRepository(directory)
    val offline = CopyOnWriteArrayList<Boolean>()
    val logged = CopyOnWriteArrayList<String>()
    val wirings: Wirings =
        synced.wirings(
            { command, directory, output, limit, stop ->
                val without = "--offline" in command
                offline += without
                if (without && (offline.size == 1 || !fetched)) {
                    output.writeText("No cached version of com.example:rules:1.0 available for offline mode.\n")
                    1
                } else {
                    val unread = if (without) "" else "\"compileKotlin\": \"$UNREAD_ONLINE\""
                    val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "unread": {$unread}, "sections": {}}"""
                    synced.report(synced.main, """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}""", app, emptyMap())
                    GradleProcess.run(command, directory, output, limit, stop)
                }
            },
            Instant::now,
            logged::add,
        )
}

private class Quieted(
    directory: Path
) {
    val synced = SyncedRepository(directory)
    val script: Path = synced.main.resolve("app/build.gradle")
    val later = Later()
    val logged = CopyOnWriteArrayList<String>()
    private val began: Instant = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS)
    private val passed = AtomicLong()
    private val age = AtomicLong()
    val wirings: Wirings

    init {
        synced.quiet = QUIET
        synced.stamped = { (Files.getAttribute(script, "unix:ctime") as FileTime).toInstant().plusMillis(age.get()) }
        wirings = synced.wirings(GradleProcess, { began.plusMillis(passed.get()) }, later, logged::add)
        wirings.sync(synced.worktree)
    }

    fun pass(millis: Long) {
        passed.addAndGet(millis)
        age.addAndGet(millis)
    }

    fun write(content: String, ago: Long) {
        script.writeText(content)
        age.set(ago)
    }

    fun runs(): Int =
        synced.runs(synced.main)
}
private const val APP = """{"path": ":app", "dir": "app", "script": "app/build.gradle"}"""
private const val STATE = """{"bytes": "AAEC", "local": [], "fetched": ["$FETCHED_LIB"]}"""
private const val FORMATTED_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"spotless": {"lib": ["$FETCHED_LIB"], "formats": [
  {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], "steps": [{"name": "ktlint", "state": "held"}]}
]}}}"""

private const val BUF_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"buf": {"dir": "", "modules": [],
  "exe": "/cache/modules-2/files-2.1/build.buf/buf/1.71.0/0a1b/buf-1.71.0-osx-aarch_64.exe"}}}"""

class WiringsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `clears sync output from the previous worker`() {
        val synced = SyncedRepository(temporary)
        val left = synced.home.scratch.resolve("sync/0a1b/%app.json")
        left.parent.createDirectories()
        left.writeText("{}")

        synced.wirings().clear()

        assertThat(synced.home.scratch.resolve("sync").exists()).isFalse()
    }

    @Test
    fun `sync saves project reports for the worktree to use`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: 2 projects in ")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `records which checkout reads the stored models and refreshes the record after a day`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val marker = synced.models().single().parent.parent.resolve(CHECKOUT)
        var now = Instant.parse("2026-12-27T12:00:00Z")
        val wirings = synced.wirings(GradleProcess, { now }) {}
        Files.deleteIfExists(marker)

        wirings.sync(synced.worktree)
        val first = marker.readText()
        Files.delete(marker)
        now += Duration.ofHours(23)
        wirings.sync(synced.worktree)
        val within = marker.exists()
        now += Duration.ofHours(2)
        wirings.sync(synced.worktree)

        assertThat(first).isEqualTo(synced.main.toString())
        assertThat(within).isFalse()
        assertThat(marker.readText()).isEqualTo(synced.main.toString())
    }

    @Test
    fun `retries a failed checkout registration the next time it reads the cached models`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val marker = synced.models().single().parent.parent.resolve(CHECKOUT)
        val wirings = synced.wirings(GradleProcess, { Instant.parse("2026-12-27T12:00:00Z") }) {}
        Files.deleteIfExists(marker)
        marker.createDirectories()

        wirings.sync(synced.worktree)
        val unwritten = marker.isDirectory()
        Files.delete(marker)
        wirings.sync(synced.worktree)

        assertThat(unwritten).isTrue()
        assertThat(marker.readText()).isEqualTo(synced.main.toString())
    }

    @Test
    fun `retries sync online when Gradle cannot run offline`() {
        val synced = SyncedRepository(temporary)
        val offline = CopyOnWriteArrayList<Boolean>()
        val wirings =
            synced.wirings(
                { command, directory, output, limit, stop ->
                    offline += "--offline" in command
                    if ("--offline" in command) {
                        output.writeText("No cached version of com.example:rules:1.0 available for offline mode.\n")
                        1
                    } else {
                        GradleProcess.run(command, directory, output, limit, stop)
                    }
                },
                Instant::now,
            ) {}

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: 2 projects in ")
        assertThat(offline).containsExactly(true, false).inOrder()
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
    }

    @Test
    fun `an offline sync reads classpaths left unread by the online sync`() {
        val following = Following(temporary, fetched = true)

        following.wirings.sync(following.synced.worktree)
        await { following.offline.size == 3 && following.wirings.underWay() == 0 }
        following.wirings.need(following.synced.worktree, SOURCE)

        assertThat(following.offline).containsExactly(true, false, true).inOrder()
        assertThat(following.wirings.of(following.synced.worktree).at("app")?.unread).isEmpty()
        assertThat(following.synced.synced.map { it.trigger to it.outcome })
            .containsExactly("the sync command asked for it" to "stored", "a sync with the network left compile classpaths unread" to "stored")
            .inOrder()
        assertThat(following.logged).contains(
            "sync of ${following.synced.main} . is followed by one without the network: a sync with the network left compile classpaths unread"
        )
    }

    @Test
    fun `a failed offline follow-up preserves the online sync result without retrying`() {
        val following = Following(temporary, fetched = false)

        following.wirings.sync(following.synced.worktree)
        await { following.offline.size == 3 && following.wirings.underWay() == 0 }
        following.wirings.need(following.synced.worktree, SOURCE)

        assertThat(following.offline).containsExactly(true, false, true).inOrder()
        assertThat(following.wirings.of(following.synced.worktree).at("app")?.unread).containsExactly("compileKotlin", UNREAD_ONLINE)
        assertThat(following.synced.synced.map { it.outcome }).containsExactly("stored", "failed").inOrder()
        assertThat(following.wirings.failed()).isEmpty()
        assertThat(following.wirings.outdated(following.synced.worktree, SOURCE)).isEmpty()
        assertThat(following.wirings.underWay()).isEqualTo(0)
    }

    @Test
    fun `reports the Gradle output location without retrying sync for failures unrelated to offline mode`() {
        val synced = SyncedRepository(temporary)
        val runs = CopyOnWriteArrayList<List<String>>()
        val wirings =
            synced.wirings(
                { command, _, output, _, _ ->
                    runs += command
                    output.writeText("FAILURE: Build failed with an exception.\n")
                    1
                },
                Instant::now,
            ) {}

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: Gradle exit 1, see ${synced.home.logs.resolve("sync.log")} in ")
        assertThat(synced.synced.single().outcome).isEqualTo("failed")
        assertThat(synced.synced.single().failure).isEqualTo("Gradle exit 1, see ${synced.home.logs.resolve("sync.log")}")
        assertThat(synced.synced.single().trigger).isEqualTo("the sync command asked for it")
        assertThat(synced.synced.single().triggerPath).isNull()
        assertThat(synced.synced.single().routed).isNull()
        assertThat(runs).hasSize(1)
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `reports Gradle startup failures and saves no sync results`() {
        val synced = SyncedRepository(temporary)
        val log = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings({ _, _, _, _, _ -> throw IOException("cannot run gradlew") }, Instant::now, log::add)

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: failed: java.io.IOException: cannot run gradlew in ")
        assertThat(log.single { it.startsWith("sync of ") }).contains("failed: java.io.IOException: cannot run gradlew")
        assertThat(synced.models()).isEmpty()
        assertThat(synced.agp(wirings)).isNull()
    }

    @Test
    fun `stops Gradle and reports a timeout if the time limit expires or sync is cancelled`() {
        val directory = temporary.resolve("gradle-process").createDirectories()
        val waits = listOf("/bin/sh", "-c", "read forever < /dev/zero")
        val stopped = CompletableFuture.completedFuture(Unit)

        val late = GradleProcess.run(waits, directory, directory.resolve("late.log"), Duration.ofMillis(1), CompletableFuture())
        val ended = GradleProcess.run(waits, directory, directory.resolve("stopped.log"), SYNC_LIMIT, stopped)
        val done =
            GradleProcess.run(
                listOf("/bin/sh", "-c", "echo done; exit 3"),
                directory,
                directory.resolve("done.log"),
                SYNC_LIMIT,
                CompletableFuture()
            )

        assertThat(late).isEqualTo(TIMED_OUT)
        assertThat(ended).isEqualTo(TIMED_OUT)
        assertThat(done).isEqualTo(3)
        assertThat(directory.resolve("done.log").readText()).isEqualTo("done\n")
    }

    @Test
    fun `nothing counts as synced until the first sync finishes`() {
        val synced = SyncedRepository(temporary)
        Files.delete(synced.main.resolve("gradlew"))

        assertThat(synced.agp(synced.wirings())).isNull()
        assertThat(synced.wirings().sync(synced.worktree)).isEqualTo("${synced.main} has no Gradle wrapper and settings script to sync\n")
    }

    @Test
    fun `a checkout with identical build logic reuses the model without syncing`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val linked = synced.base.resolve("linked")
        synced.git("worktree", "add", "--quiet", "--detach", linked.toString())

        assertThat(synced.agp(synced.wirings(), Worktree(SPANS, linked, Repo(synced.main, Unwatched)))).isEqualTo("9.5.1")
        assertThat(synced.runs(linked)).isEqualTo(0)
    }

    @Test
    fun `uses the last model after build logic changes until a relevant file triggers a sync`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.report(synced.main, "9.6.0")
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(1)

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.models()).hasSize(2)
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `a worker that has seen the worktree detects build logic edits immediately and starts a sync`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        assertThat(wirings.of(synced.worktree).unsynced).isEmpty()
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        wirings.need(synced.worktree, "gradle.properties")
        wirings.settle(synced.worktree, "gradle.properties", SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `checks partly watched build logic once per span and again for each requested build logic file`() {
        val synced = SyncedRepository(temporary)
        val looks = AtomicInteger()
        synced.asked = { root, arguments ->
            if (arguments.take(2) == BUILDS_ASKED) {
                looks.incrementAndGet()
            }
            gitOutput(root, arguments)
        }
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.of(synced.worktree)
        val before = looks.get()

        SPANS.open().use { span ->
            span.during {
                listOf(SOURCE, "app/src/main/kotlin/B.kt", "gradle.properties", "gradle.properties", "build.gradle", SOURCE).forEach {
                    wirings.need(synced.worktree, it)
                }
            }
        }

        assertThat(looks.get() - before).isEqualTo(3)
    }

    @Test
    fun `the first file checks the worktree just once if a check is due, inside or outside a batch`() {
        val synced = SyncedRepository(temporary)
        val looks = AtomicInteger()
        synced.asked = { root, arguments ->
            if (arguments.take(2) == BUILDS_ASKED) {
                looks.incrementAndGet()
            }
            gitOutput(root, arguments)
        }
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = looks.get()

        SPANS.open().use { span -> span.during { listOf(SOURCE, "app/src/main/kotlin/B.kt").forEach { wirings.need(synced.worktree, it) } } }
        val within = looks.get() - before
        wirings.sync(synced.worktree)
        val between = looks.get()
        wirings.need(synced.worktree, SOURCE)

        assertThat(listOf(within, looks.get() - between)).containsExactly(1, 1).inOrder()
    }

    @Test
    fun `a worktree check reads changed build logic and starts a sync when that file is first after sync`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        wirings.need(synced.worktree, "gradle.properties")
        wirings.settle(synced.worktree, "gradle.properties", SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `after a worktree check, the batch and the sync it triggers each query git once for mismatched build logic`() {
        val synced = SyncedRepository(temporary)
        val asking = CopyOnWriteArrayList<Thread>()
        synced.asked = { root, arguments ->
            if ("--others" in arguments) {
                asking += Thread.currentThread()
            }
            gitOutput(root, arguments)
        }
        val begun = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val stalled =
            SyncRunner { command, directory, output, limit, stop ->
                begun.countDown()
                ended.await()
                GradleProcess.run(command, directory, output, limit, stop)
            }
        synced.wirings().sync(synced.worktree)
        val wirings = synced.wirings(stalled, Instant::now) {}
        wirings.of(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        asking.clear()
        val files = (1..LOGIC_ASKERS).map { "app/src/main/kotlin/File$it.kt" }

        try {
            SPANS.open().use { span -> span.during { files.forEach { wirings.need(synced.worktree, it) } } }
            begun.await()
            val asked = asking.partition { it === Thread.currentThread() }

            assertThat(listOf(asked.first.size, asked.second.size)).containsExactly(1, 1).inOrder()
        } finally {
            ended.countDown()
            wirings.settle(synced.worktree, files.first(), SYNC_LIMIT)
        }
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `reads build logic changed after the span's worktree check and triggers sync`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)

        SPANS.open().use { span ->
            span.during {
                wirings.need(synced.worktree, SOURCE)
                synced.main.resolve("gradle.properties").writeText("changed=true\n")
                synced.report(synced.main, "9.6.0")
                wirings.need(synced.worktree, "gradle.properties")
            }
        }
        wirings.settle(synced.worktree, "gradle.properties", SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `outside a span each file request rechecks partly watched build logic`() {
        val synced = SyncedRepository(temporary)
        val looks = AtomicInteger()
        synced.asked = { root, arguments ->
            if (arguments.take(2) == BUILDS_ASKED) {
                looks.incrementAndGet()
            }
            gitOutput(root, arguments)
        }
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.of(synced.worktree)
        val before = looks.get()

        repeat(3) { wirings.need(synced.worktree, SOURCE) }

        assertThat(looks.get() - before).isEqualTo(3)
    }

    @Test
    fun `an external build logic edit triggers a sync for the previously requested file`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        val told = watching.change(synced.main.resolve("gradle.properties"))
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(told).isEqualTo(1)
        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `retries build discovery when git gives no answer and syncs the worktree once git responds`() {
        val synced = SyncedRepository(temporary)
        val silent = AtomicBoolean(true)
        synced.watching = FakeWatching()
        synced.asked = { root, arguments -> if (silent.get()) null else gitOutput(root, arguments) }
        val wirings = synced.wirings()

        wirings.need(synced.worktree, SOURCE)
        val unknown = wirings.of(synced.worktree).unsynced
        val unlisted = wirings.of(synced.worktree).unlisted
        val refused = wirings.sync(synced.worktree)
        val described = wirings.describe(synced.worktree)
        silent.set(false)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(unknown).isEmpty()
        assertThat(unlisted).isEqualTo(true)
        assertThat(wirings.of(synced.worktree).unlisted).isEqualTo(false)
        assertThat(refused).isEqualTo("git gave no answer about which Gradle builds ${synced.main} has, so nothing is synced\n")
        assertThat(described).containsExactly("git gave no answer about which Gradle builds it has")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `keeps the previous wiring after a change and retries until git responds`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        val silent = AtomicBoolean()
        val listed = AtomicInteger()
        synced.watching = watching
        synced.asked = { root, arguments ->
            if ("*/settings.gradle" in arguments) {
                listed.incrementAndGet()
            }
            if (silent.get()) null else gitOutput(root, arguments)
        }
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = wirings.of(synced.worktree)
        val asked = listed.get()
        silent.set(true)

        watching.change(synced.main.resolve("gradle.properties"))
        val during = wirings.of(synced.worktree)
        val unanswered = listed.get() - asked
        silent.set(false)
        val after = wirings.of(synced.worktree)
        val answered = listed.get() - asked
        wirings.of(synced.worktree)

        assertThat(during).isSameInstanceAs(before)
        assertThat(after).isSameInstanceAs(before)
        assertThat(unanswered).isAtLeast(1)
        assertThat(answered).isEqualTo(unanswered + 1)
        assertThat(listed.get() - asked).isEqualTo(answered)
    }

    @Test
    fun `logs a failed build logic read and still syncs after the next change`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val log = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(GradleProcess, Instant::now, log::add)
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        val properties = synced.main.resolve("gradle.properties")
        properties.writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")
        properties.toFile().setReadable(false)
        try {
            watching.change(properties)
        } finally {
            properties.toFile().setReadable(true)
        }
        val failed = log.filter { it.startsWith("look at ${synced.main} after a change failed: ") }

        watching.change(properties)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(failed.single()).contains("AccessDeniedException")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
    }

    @Test
    fun `uses each variant named by the requested tasks once for subsequent analysis in the worktree`() {
        val synced = SyncedRepository(temporary)
        val variants = """{"lintRelease": ["release"], "lintDebug": ["debug", "release"]}"""
        val lint = """{"lint": {"agp": "9.5.1", "variants": $variants}}"""
        val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": $lint}"""
        synced.report(synced.main, """{"path": ":", "dir": "", "script": "build.gradle"}""", app, emptyMap())
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)

        wirings.prefer(synced.worktree, mapOf("lint" to setOf("lint")), listOf(SOURCE))
        val unnamed = wirings.preferred(synced.worktree)
        wirings.prefer(synced.worktree, mapOf("lintRelease" to setOf("lint")), listOf(SOURCE))
        wirings.prefer(synced.worktree, mapOf("lintDebug" to setOf("lint", "detekt")), listOf(SOURCE, "README.md"))

        assertThat(unnamed).isEmpty()
        assertThat(wirings.preferred(synced.worktree)).containsExactly("release", "debug").inOrder()
    }

    @Test
    fun `rereads changed build logic on lookup but skips sync if no file was requested`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = wirings.of(synced.worktree)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        val untold = wirings.of(synced.worktree)

        watching.change(synced.main.resolve("gradle.properties"))

        assertThat(untold).isSameInstanceAs(before)
        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `nearby unrelated edits leave cached wiring intact`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        val before = wirings.of(synced.worktree)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")

        val told = watching.change(synced.main.resolve("README.md"))

        assertThat(told).isEqualTo(1)
        assertThat(wirings.of(synced.worktree)).isSameInstanceAs(before)
        assertThat(wirings.underWay()).isEqualTo(0)
    }

    @Test
    fun `rereads build logic after missed change events`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        watching.overflow()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
    }

    @Test
    fun `watches build, script plugin and model directories and watches build sources recursively`() {
        val synced = SyncedRepository(temporary)
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.of(synced.worktree)
        val watch = watching.watches.single { synced.main in it.directories }

        assertThat(watch.directories).contains(synced.main.resolve("gradle"))
        assertThat(watch.directories.filter { it.startsWith(synced.home.sync) }).hasSize(1)
        assertThat(watch.trees).containsExactly(synced.main.resolve("buildSrc"))
        assertThat(watch.skip(synced.main.resolve("buildSrc/.gradle"))).isTrue()
        assertThat(watch.skip(synced.main.resolve("buildSrc/src/main/kotlin/build"))).isFalse()
    }

    @Test
    fun `ignores models saved by older workers in a different format`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val stored = synced.models().single()
        assertThat(stored.readText()).contains("\"format\":3")
        stored.writeText(stored.readText().replace("\"format\":3", "\"format\":2"))

        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(synced.agp(wirings)).isNull()
    }

    @Test
    fun `reads a model in an older worker's format only once until it changes`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val stored = synced.models().single()
        val current = stored.readText()
        val written = stored.toFile().lastModified()
        stored.writeText(current.replace("\"format\":3", "\"format\":2"))
        stored.toFile().setLastModified(written)
        val wirings = synced.wirings()
        val earlier = wirings.describe(synced.worktree)
        stored.writeText(current)
        stored.toFile().setLastModified(written)

        assertThat(earlier.single()).contains("not synced")
        assertThat(wirings.describe(synced.worktree)).isEqualTo(earlier)
    }

    @Test
    fun `sync keeps shared data for sections the worker cannot parse`() {
        val synced = SyncedRepository(temporary)
        synced.main.resolve("reported/shared/sample").createDirectories().resolve("x.json").writeText("""{"kept": true}""")

        synced.wirings().sync(synced.worktree)
        synced.wirings().sync(synced.worktree)

        assertThat(synced.models().single().readText()).contains(""""sample":{"x":{"kept":true}}""")
    }

    @Test
    fun `uses a stale model until the next sync when the sync script or logic changes`() {
        for ((index, part) in listOf(Home::syncScript, { home: Home -> home.syncLogic.resolve("sync.jar") }).withIndex()) {
            val synced = SyncedRepository(temporary.resolve("part$index"))
            val file = part(synced.home)
            file.parent.createDirectories()
            file.writeText("reports one thing")
            synced.wirings().sync(synced.worktree)
            assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

            file.writeText("reports another")
            val wirings = synced.wirings()

            assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
            assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        }
    }

    @Test
    fun `work that read the old model sees the new one immediately`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// changed\n")

        val outdated =
            SPANS.open().use { span ->
                span.during {
                    wirings.need(synced.worktree, SOURCE)
                    wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
                    wirings.outdated(synced.worktree, SOURCE)
                }
            }

        assertThat(outdated).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `resyncs immediately only if the build script changed again since the last sync`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        val script = synced.main.resolve("app/build.gradle")
        wirings.sync(synced.worktree)

        script.writeText("// changed once\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        await { wirings.underWay() == 0 }
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
        wirings.need(synced.worktree, SOURCE)
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(2)

        script.writeText("// changed twice\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(synced.runs(synced.main)).isEqualTo(3)
    }

    @Test
    fun `caches sync errors until inputs change and skips the online retry`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        assertThat(wirings.sync(synced.worktree)).startsWith(".: Gradle exit 1, see ")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(wirings.failure(synced.worktree, SOURCE)).isEqualTo("A problem occurred configuring project ':app'.\n> Not allowed here")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(synced.home.logs.resolve("sync.log").readText()).contains("> Not allowed here")
        synced.main.resolve("app/build.gradle").writeText("// allowed\n")
        assertThat(wirings.failure(synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `another module's file gets the same build sync failure without a retry`() {
        val synced = SyncedRepository(temporary)
        val other = "lib/src/main/kotlin/B.kt"
        synced.main.resolve(other).also { it.parent.createDirectories() }.writeText("class B")
        synced.main.resolve("lib/build.gradle").writeText("// lib\n")
        synced.git("add", "-A")
        synced.git("commit", "-q", "-m", "lib")
        val logged = CopyOnWriteArrayList<String>()
        val began = Instant.parse("2030-01-01T00:00:00Z")
        synced.stamped = { Instant.now().plus(SETTLED) }
        val wirings = synced.wirings(GradleProcess, { began }, logged::add)
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val once = synced.runs(synced.main)

        wirings.need(synced.worktree, other)
        wirings.settle(synced.worktree, other, SYNC_LIMIT)
        wirings.need(synced.worktree, SOURCE)
        val again = synced.runs(synced.main)
        val said = wirings.failure(synced.worktree, other)
        val first = wirings.failure(synced.worktree, SOURCE)
        synced.main.resolve("lib/build.gradle").writeText("// lib, changed\n")
        wirings.need(synced.worktree, other)
        wirings.settle(synced.worktree, other, SYNC_LIMIT)

        assertThat(once).isEqualTo(1)
        assertThat(again).isEqualTo(1)
        assertThat(said).startsWith("A problem occurred configuring project ':app'.")
        assertThat(first).startsWith("A problem occurred configuring project ':app'.")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(logged.single { " is not asked for before " in it })
            .isEqualTo(
                "sync of ${synced.main} . is not asked for before 2030-01-01T00:01:00Z: its build logic has no synced model, and the " +
                    "sync asked for at 2030-01-01T00:00:00Z failed with the same build logic, since when no build script of lib and no " +
                    "settings script of the build was changed"
            )
    }

    @Test
    fun `retries a failed sync for another module when its build script changes with the same mtime`() {
        val synced = SyncedRepository(temporary)
        val other = "lib/src/main/kotlin/B.kt"
        val script = synced.main.resolve("lib/build.gradle")
        synced.main.resolve(other).also { it.parent.createDirectories() }.writeText("class B")
        script.writeText("// lib\n")
        synced.git("add", "-A")
        synced.git("commit", "-q", "-m", "lib")
        synced.stamped = { Instant.now().plus(SETTLED) }
        val wirings = synced.wirings()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val dated = Files.getLastModifiedTime(script)

        script.writeText("// lib, mended\n")
        Files.setLastModifiedTime(script, dated)
        wirings.need(synced.worktree, other)
        wirings.settle(synced.worktree, other, SYNC_LIMIT)

        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `retries a failed sync for another module if its script was too new to detect later edits`() {
        val synced = SyncedRepository(temporary)
        val other = "lib/src/main/kotlin/B.kt"
        synced.main.resolve(other).also { it.parent.createDirectories() }.writeText("class B")
        synced.main.resolve("lib/build.gradle").writeText("// lib\n")
        synced.git("add", "-A")
        synced.git("commit", "-q", "-m", "lib")
        synced.stamped = { Instant.EPOCH }
        val wirings = synced.wirings()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        wirings.need(synced.worktree, other)
        wirings.settle(synced.worktree, other, SYNC_LIMIT)
        wirings.need(synced.worktree, other)
        wirings.settle(synced.worktree, other, SYNC_LIMIT)

        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `retries lock failures after 15 seconds and increases the delay on later retries`() {
        val synced = SyncedRepository(temporary)
        val later = Later()
        var now = Instant.parse("2030-01-01T00:00:00Z")
        val wirings = synced.wirings(GradleProcess, { now }, later) {}
        wirings.sync(synced.worktree)
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE.replace(CONFIGURING, LOCKED))
        synced.main.resolve("app/build.gradle").writeText("// changed\n")

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val first = wirings.failed(synced.worktree, SOURCE)
        now = now.plusSeconds(15)
        later.runNext()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val second = wirings.failed(synced.worktree, SOURCE)

        assertThat(first?.told)
            .isEqualTo(
                "failed at 2030-01-01T00:00:00Z (Timeout waiting to lock build logic queue. It is currently in use by another process.) " +
                    "and is tried again at 2030-01-01T00:00:15Z, or sooner when a build script changes"
            )
        assertThat(second?.told).contains("and is tried again at 2030-01-01T00:05:15Z, or sooner")
        assertThat(later.delays).containsExactly(Duration.ofSeconds(15), Duration.ofMinutes(5)).inOrder()
        assertThat(synced.runs(synced.main)).isEqualTo(3)
        assertThat(wirings.describe(synced.worktree).single { it.startsWith(".:") }).contains(", last sync ${second?.told}, see ")
        assertThat(wirings.failed().map { it.root }).containsExactly(synced.main)
    }

    @Test
    fun `the worker retries an initial sync after a lock failure in 15 seconds even without edits`() {
        val synced = SyncedRepository(temporary)
        val later = Later()
        var now = Instant.parse("2030-01-01T00:00:00Z")
        val log = mutableListOf<String>()
        val wirings = synced.wirings(GradleProcess, { now }, later, log::add)
        val standIn = synced.main.resolve("gradlew").readText()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE.replace(CONFIGURING, LOCKED))

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val failed = wirings.failed(synced.worktree, SOURCE)
        val reason = wirings.outdated(synced.worktree, SOURCE).map { it.second }
        synced.main.resolve("gradlew").writeText(standIn)
        now = now.plusSeconds(15)
        later.runNext()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(failed?.told).contains("and is tried again at 2030-01-01T00:00:15Z, or sooner when a build script changes")
        assertThat(reason).containsExactly("its build logic has no synced model")
        assertThat(later.delays).containsExactly(Duration.ofSeconds(15))
        assertThat(log.count { " asked for: its build logic has no synced model" in it }).isEqualTo(2)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
        assertThat(wirings.failed(synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `retries after 1, 5 and 20 minutes, then only on a file edit or check after an hour`() {
        val synced = SyncedRepository(temporary)
        val later = Later()
        var now = Instant.parse("2030-01-01T00:00:00Z")
        val wirings = synced.wirings(GradleProcess, { now }, later) {}
        wirings.sync(synced.worktree)
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// changed\n")

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        repeat(3) {
            later.runNext()
            wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        }
        val last = wirings.failed(synced.worktree, SOURCE)
        now = now.plus(Duration.ofMinutes(59))
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val rested = synced.runs(synced.main)
        now = now.plus(Duration.ofMinutes(1))
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(later.delays).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(20)).inOrder()
        assertThat(last?.told)
            .isEqualTo(
                "failed at 2030-01-01T00:00:00Z (A problem occurred configuring project ':app'.) and is tried again for a file of " +
                    "the build changed or checked after 2030-01-01T01:00:00Z, or sooner when a build script changes"
            )
        assertThat(rested).isEqualTo(5)
        assertThat(synced.runs(synced.main)).isEqualTo(6)
    }

    @Test
    fun `a failed manual sync reports and retries immediately only on a file change or check`() {
        val synced = SyncedRepository(temporary)
        val later = Later()
        val wirings = synced.wirings(GradleProcess, { Instant.parse("2030-01-01T00:00:00Z") }, later) {}
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        wirings.sync(synced.worktree)
        val failed = wirings.failed().single()
        val described = wirings.describe(synced.worktree).single { it.startsWith(".:") }
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(failed.told)
            .isEqualTo(
                "failed at 2030-01-01T00:00:00Z (A problem occurred configuring project ':app'.) and is tried again only for a file " +
                    "of the build changed or checked"
            )
        assertThat(described).contains(", last sync ${failed.told}, see ")
        assertThat(later.delays).containsExactly(Duration.ofMinutes(1))
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `clears sync failures on success, a build script change or a retry that no longer needs a sync`() {
        val synced = SyncedRepository(temporary)
        val later = Later()
        val wirings = synced.wirings(GradleProcess, Instant::now, later) {}
        wirings.sync(synced.worktree)
        assertThat(wirings.failed(synced.worktree, SOURCE)).isNull()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        synced.main.resolve("app/build.gradle").writeText("// app\n")
        later.runNext()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(wirings.failed(synced.worktree, SOURCE)).isNull()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `waits for the file's build to finish syncing and returns immediately if no sync is running`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        val go = synced.base.resolve("go")
        wirings.sync(synced.worktree)
        assertThat(wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)).isFalse()

        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN.replace("echo run", "while [ ! -e \"$go\" ]; do sleep 0.05; done; echo run"))
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        wirings.need(synced.worktree, SOURCE)

        assertThat(wirings.syncing(synced.worktree, SOURCE)).isNotNull()
        go.writeText("")
        assertThat(wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)).isTrue()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
        assertThat(wirings.syncing(synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `inspecting an unsynced checkout skips sync until a relevant file needs it`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isNull()
        assertThat(wirings.describe(synced.worktree)).containsExactly(".: not synced")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(0)

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.models()).hasSize(1)
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `selects the synced model matching the worktree's script from two versions`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        synced.report(synced.main, "9.6.0")
        synced.wirings().sync(synced.worktree)

        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        synced.main.resolve("app/build.gradle").writeText("// app\n")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
    }

    @Test
    fun `treats other versions as unsynced when the model holds jars for the catalog's pinned version`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("2.0.0", "2.1.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.of(synced.worktree).at("")!!.detekt!!.version).isEqualTo("2.0.0")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `sync stores only Spotless steps referenced by a project`() {
        val synced = SyncedRepository(temporary)
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE, "unnamed" to STATE))

        synced.wirings().sync(synced.worktree)
        val wiring = synced.wirings().of(synced.worktree)

        assertThat(wiring.state("held")!!.fetched).containsExactly(FETCHED_LIB)
        assertThat(wiring.state("unnamed")).isNull()
    }

    @Test
    fun `changing a catalog version used by Spotless requires a new sync`() {
        val synced = SyncedRepository(temporary)
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE))
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("4.12.0", "4.13.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.of(synced.worktree).state("held")).isNotNull()
    }

    @Test
    fun `changing the buf executable version in the catalog requires a new sync`() {
        val synced = SyncedRepository(temporary)
        val catalog =
            SYNCED_CATALOG.replace("[libraries]", "buf = \"1.71.0\"\n\n[libraries]") +
                "buf = { module = \"build.buf:buf\", version.ref = \"buf\" }\n"
        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog)
        synced.report(synced.main, BUF_ROOT, APP, emptyMap())
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog.replace("1.71.0", "1.76.0"))

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `staging or committing build logic leaves its fingerprint unchanged`() {
        val synced = SyncedRepository(temporary)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.wirings().sync(synced.worktree)

        synced.git("add", "build.gradle")
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()
        synced.git("commit", "--quiet", "-m", "changed")

        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()
        assertThat(synced.models().size).isEqualTo(1)
    }

    @Test
    fun `checks untracked build logic by content regardless of filename and skips nested repos`() {
        val synced = SyncedRepository(temporary)
        val added = synced.main.resolve("buildSrc/sp ace").createDirectories().resolve("\u00fc.kt")
        added.writeText("class First\n")
        git(synced.main.resolve("buildSrc/nested").createDirectories(), listOf("init", "--quiet"))
        synced.main.resolve("buildSrc/nested/Inside.kt").writeText("class Inside\n")
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        added.writeText("class Second\n")

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `can still fingerprint build logic when an included build is outside the checkout`() {
        val synced = SyncedRepository(temporary)
        synced.report(
            synced.main,
            """{"path": ":", "dir": "", "script": "build.gradle", "included": ["/elsewhere/conventions"]}""",
            APP,
            emptyMap()
        )
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("build.gradle").writeText("// root, changed\n")

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `reports affected projects only for known changes limited to build scripts during sync`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        synced.report(synced.main, rootProject, """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {}}""", emptyMap())
        val told = mutableListOf<Set<String>?>()
        val runner =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    GradleProcess.run(command, directory, output, limit, stop)

                override fun interrupted(build: Path, rewritten: Set<String>?) {
                    told.add(rewritten)
                }
            }
        val wirings = synced.wirings(runner, Instant::now) {}
        val writes = { files: List<String> ->
            val edits = files.joinToString("") { "echo '# written' >> \"\$here/$it\"\n" }
            synced.main.resolve("gradlew").writeText("${GRADLE_STAND_IN}sleep 0.05\n$edits")
        }

        writes(listOf("app/build.gradle"))
        wirings.sync(synced.worktree)
        standIn(synced.main)
        wirings.sync(synced.worktree)
        val stored = told.toList()
        val script = listOf("app/build.gradle")
        for (files in listOf(script, script + "app/gradle.properties", listOf("gradle/libs.versions.toml"), listOf("build.gradle"))) {
            writes(files)
            wirings.sync(synced.worktree)
        }

        assertThat(stored).containsExactly(null)
        assertThat(told.drop(1)).containsExactly(setOf(":app"), null, null, null).inOrder()
    }

    @Test
    fun `reports the module for a backdated script replacement but no modules if properties change too`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        synced.report(synced.main, rootProject, """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {}}""", emptyMap())
        synced.main.resolve("app/gradle.properties").writeText("kept=1\n")
        synced.stamped = { Instant.now().plus(SETTLED) }
        val told = mutableListOf<Set<String>?>()
        val runner =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    GradleProcess.run(command, directory, output, limit, stop)

                override fun interrupted(build: Path, rewritten: Set<String>?) {
                    told.add(rewritten)
                }
            }
        val wirings = synced.wirings(runner, Instant::now) {}
        val replaces = { replaced: String, written: String ->
            val edits = "echo '# replaced' >> \"\$here/$replaced\"\ntouch -t 200001010000 \"\$here/$replaced\"\n$written"
            synced.main.resolve("gradlew").writeText("${GRADLE_STAND_IN}sleep 0.05\n$edits")
        }
        wirings.sync(synced.worktree)

        replaces("app/build.gradle", "")
        wirings.sync(synced.worktree)
        replaces("app/gradle.properties", "echo '// written' >> \"\$here/app/build.gradle\"\n")
        wirings.sync(synced.worktree)

        assertThat(told).containsExactly(setOf(":app"), null).inOrder()
    }

    @Test
    fun `discards a sync if a build script changes mid-sync and retries on the next relevant file`() {
        val synced = SyncedRepository(temporary)
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(GradleProcess, Instant::now, logged::add)
        val edits = "sleep 0.05\necho '// written while Gradle ran' >> \"\$here/app/build.gradle\"\n"
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits)

        assertThat(wirings.sync(synced.worktree)).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(logged.single { " stores nothing: " in it }).contains(" began at ")
        assertThat(logged.single { " stores nothing: " in it })
            .endsWith(" stores nothing: app/build.gradle was changed since, by what the file system says of it or by what it holds")
        assertThat(synced.models()).isEmpty()

        standIn(synced.main)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        await { wirings.underWay() == 0 }
        assertThat(synced.models()).hasSize(1)
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(synced.synced.map { it.outcome }).containsExactly("changed", "stored").inOrder()
    }

    @Test
    fun `discards the model and keeps the file waiting if a backdated script replaces one during sync`() {
        val synced = SyncedRepository(temporary)
        val logged = CopyOnWriteArrayList<String>()
        synced.stamped = { Instant.now().plus(SETTLED) }
        val wirings = synced.wirings(GradleProcess, Instant::now, logged::add)
        val edits = "echo '// written while Gradle ran' >> \"\$here/app/build.gradle\"\ntouch -t 200001010000 \"\$here/app/build.gradle\"\n"
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits)

        val said = wirings.sync(synced.worktree)

        assertThat(said).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(logged.single { " stores nothing: " in it })
            .endsWith(" stores nothing: app/build.gradle was changed since, by what the file system says of it or by what it holds")
        assertThat(synced.models()).isEmpty()
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isNotEmpty()
    }

    @Test
    fun `discards the model if a recently edited script is replaced mid-sync with the same mtime`() {
        val synced = SyncedRepository(temporary)
        synced.stamped = { Instant.EPOCH }
        val wirings = synced.wirings(GradleProcess, Instant::now) {}
        val edits =
            """
            dated=${'$'}(mktemp)
            touch -r "${'$'}here/app/build.gradle" "${'$'}dated"
            echo '// written while Gradle ran' >> "${'$'}here/app/build.gradle"
            touch -r "${'$'}dated" "${'$'}here/app/build.gradle"
            rm "${'$'}dated"
            """.trimIndent()
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits + "\n")

        val said = wirings.sync(synced.worktree)

        assertThat(said).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `saves the model even if a tool file disappears from a hidden buildSrc directory during sync`() {
        val synced = SyncedRepository(temporary)
        val kept = synced.main.resolve("buildSrc/.kotlin/sessions/kotlin-compiler-1.salive")
        kept.parent.createDirectories()
        kept.writeText("")
        val wirings = synced.wirings()
        val before = wirings.outdated(synced.worktree, SOURCE)
        synced.main.resolve("gradlew").writeText("${GRADLE_STAND_IN}rm \"\$here/buildSrc/.kotlin/sessions/kotlin-compiler-1.salive\"\n")

        val said = wirings.sync(synced.worktree)

        assertThat(before.map { it.second }).containsExactly("its build logic has no synced model")
        assertThat(said).startsWith(".: 2 projects in ")
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `saves the model when the filesystem confirms a future-dated version catalog is unchanged`() {
        val synced = SyncedRepository(temporary)
        synced.stamped = { Instant.now().plus(SETTLED) }
        val wirings = synced.wirings(GradleProcess, Instant::now) {}
        Files.setLastModifiedTime(synced.main.resolve("gradle/libs.versions.toml"), FileTime.from(Instant.now().plus(SETTLED)))

        val said = wirings.sync(synced.worktree)

        assertThat(said).startsWith(".: 2 projects in ")
        assertThat(synced.models()).hasSize(1)
    }

    @Test
    fun `logs each sync's trigger, request time, wait time, duration and runner report on one line`() {
        val synced = SyncedRepository(temporary)
        val ticks = AtomicLong()
        val runner =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    GradleProcess.run(command, directory, output, limit, stop)

                override fun report(build: Path): Routed =
                    Routed(route = "the way to $build")
            }
        val wirings = synced.wirings(runner, { Instant.parse("2100-01-01T00:00:00Z").plusSeconds(ticks.incrementAndGet()) }) {}
        wirings.of(synced.worktree)
        val reason = wirings.outdated(synced.worktree, SOURCE).single().second

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        await { wirings.underWay() == 0 }
        val entry = synced.synced.single()

        assertThat(entry.trigger).isEqualTo(reason)
        assertThat(entry.triggerPath).isEqualTo(SOURCE)
        assertThat(entry.checkout).isEqualTo("${synced.main}")
        assertThat(entry.build).isEqualTo(".")
        assertThat(entry.outcome).isEqualTo("stored")
        assertThat(entry.failure).isNull()
        assertThat(Instant.parse(entry.asked)).isLessThan(Instant.parse(entry.started))
        assertThat(entry.queueSeconds).isEqualTo(Duration.between(Instant.parse(entry.asked), Instant.parse(entry.started)).seconds.toDouble())
        assertThat(entry.seconds).isAtLeast(1.0)
        assertThat(entry.routed?.route).isEqualTo("the way to ${synced.main}")
        assertThat(GradleProcess.report(synced.main)).isNull()
    }

    @Test
    fun `discards sync results if a build logic file is deleted during sync`() {
        val synced = SyncedRepository(temporary)
        synced.main.resolve("gradle/extra.gradle").writeText("// extra\n")
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + "rm \"\$here/gradle/extra.gradle\"\n")
        val logged = CopyOnWriteArrayList<String>()

        assertThat(synced.wirings(GradleProcess, Instant::now, logged::add).sync(synced.worktree))
            .startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(
            logged.single {
                " stores nothing: " in it
            }
        ).endsWith(" stores nothing: gradle/extra.gradle is no longer among the build logic")
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `discards sync results if a version catalog changes during sync`() {
        val synced = SyncedRepository(temporary)
        val edits = "sleep 0.05\necho '# written while Gradle ran' >> \"\$here/gradle/libs.versions.toml\"\n"
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits)

        assertThat(synced.wirings().sync(synced.worktree)).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `settings changes invalidate build logic unless only project includes change`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)

        synced.main.resolve("settings.gradle").writeText("include ':app'\ninclude(':added')\n")
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("settings.gradle").writeText("includeBuild 'tools'\ninclude ':app'\n")
        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `shows a sync queued behind another build's sync only until it starts`() {
        val first = SyncedRepository(temporary.resolve("first"))
        val second = SyncedRepository(temporary.resolve("second"))
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held =
            SyncRunner { command, directory, output, limit, stop ->
                begun.countDown()
                release.await()
                GradleProcess.run(command, directory, output, limit, stop)
            }
        val wirings = first.wirings(held, Instant::now) {}
        wirings.of(first.worktree)
        wirings.of(second.worktree)

        wirings.need(first.worktree, SOURCE)
        begun.await()
        wirings.need(second.worktree, SOURCE)
        val waiting = wirings.routes()
        release.countDown()
        wirings.settle(first.worktree, SOURCE, SYNC_LIMIT)
        wirings.settle(second.worktree, SOURCE, SYNC_LIMIT)

        assertThat(waiting.single()).startsWith("sync of ${second.main} .: asked for at ")
        assertThat(waiting.single()).endsWith(", waiting behind the sync of ${first.main} .")
        assertThat(wirings.routes()).isEmpty()
    }

    @Test
    fun `reports a build script mismatch only if Gradle read different content from disk`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        val app = { read: String -> """{"path": ":app", "dir": "app", "script": "app/build.gradle", "read": "$read", "sections": {}}""" }
        val held = apiSha256(synced.main.resolve("app/build.gradle").readBytes())
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(GradleProcess, Instant::now, logged::add)
        synced.report(synced.main, rootProject, app(held), emptyMap())
        wirings.sync(synced.worktree)
        val agreeing = logged.count { ": Gradle read " in it }

        synced.report(synced.main, rootProject, app("0123456789abcdef0123"), emptyMap())
        wirings.sync(synced.worktree)

        assertThat(agreeing).isEqualTo(0)
        assertThat(
            logged.single {
                ": Gradle read " in it
            }
        ).contains(": Gradle read app/build.gradle as 0123456789ab, and the checkout has held ${held.take(12)} since ")
    }

    @Test
    fun `keys projects by the script Gradle read so stale results stay stale after edits`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        val script = synced.main.resolve("app/build.gradle")
        val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "read": "${apiSha256(script.readBytes())}", "sections": {}}"""
        synced.report(synced.main, rootProject, app, emptyMap())
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = wirings.outdated(synced.worktree, SOURCE)

        script.writeText("// app, changed\n")
        wirings.sync(synced.worktree)

        assertThat(before).isEmpty()
        assertThat(wirings.outdated(synced.worktree, SOURCE)).containsExactly("" to "app/build.gradle changed since it was synced")
    }

    @Test
    fun `two script writes trigger one sync after the last write's quiet period`() {
        val quieted = Quieted(temporary)

        quieted.write("// changed once\n", ago = 500)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        val asked = quieted.runs()
        quieted.pass(1_000)
        quieted.write("// changed twice\n", ago = 0)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        quieted.pass(500)
        quieted.later.runNext()
        val early = quieted.runs()
        quieted.pass(1_500)
        quieted.later.runNext()
        quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)
        await { quieted.wirings.underWay() == 0 }

        assertThat(asked).isEqualTo(1)
        assertThat(early).isEqualTo(1)
        assertThat(quieted.later.delays).containsExactly(Duration.ofMillis(1_500), Duration.ofMillis(1_500))
        assertThat(quieted.runs()).isEqualTo(2)
        assertThat(quieted.wirings.outdated(quieted.synced.worktree, SOURCE)).isEmpty()
        assertThat(quieted.synced.synced.count { it.triggerPath != null }).isEqualTo(1)
    }

    @Test
    fun `waits for the quiet period after a backdated build script replacement`() {
        val quieted = Quieted(temporary)

        quieted.write("// replaced\n", ago = 0)
        Files.setLastModifiedTime(quieted.script, FileTime.from(Instant.EPOCH))
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        val asked = quieted.runs()
        quieted.pass(2_000)
        quieted.later.runNext()
        quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(asked).isEqualTo(1)
        assertThat(quieted.later.delays).containsExactly(Duration.ofMillis(2_000))
        assertThat(quieted.runs()).isEqualTo(2)
    }

    @Test
    fun `skips the wait for a future-dated script unchanged throughout the quiet period`() {
        val quieted = Quieted(temporary)

        quieted.write("// dated ahead\n", ago = 0)
        Files.setLastModifiedTime(quieted.script, FileTime.from(Instant.now().plus(SETTLED)))
        quieted.pass(2_000)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(quieted.later.delays).isEmpty()
        assertThat(quieted.runs()).isEqualTo(2)
    }

    @Test
    fun `a waiter starts the sync immediately and the scheduled start does nothing`() {
        val quieted = Quieted(temporary)

        quieted.write("// changed\n", ago = 0)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        val asked = quieted.runs()
        val waited = quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)
        val settled = quieted.runs()
        quieted.pass(5_000)
        quieted.later.runNext()

        assertThat(asked).isEqualTo(1)
        assertThat(waited).isTrue()
        assertThat(settled).isEqualTo(2)
        assertThat(quieted.runs()).isEqualTo(2)
        assertThat(quieted.wirings.underWay()).isEqualTo(0)
    }

    @Test
    fun `logs and skips a delayed sync if the script reverts to its synced contents`() {
        val quieted = Quieted(temporary)
        val before = quieted.script.readText()

        quieted.write("// changed\n", ago = 0)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        quieted.write(before, ago = 0)
        quieted.pass(2_000)
        quieted.later.runNext()
        await { quieted.synced.synced.any { it.outcome == "unneeded" } }
        val waited = quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(waited).isFalse()
        assertThat(quieted.runs()).isEqualTo(1)
        assertThat(quieted.wirings.underWay()).isEqualTo(0)
        assertThat(
            quieted.logged.last()
        ).isEqualTo("sync of ${quieted.synced.main} .: not run, since nothing it was asked for needs it any more")
        assertThat(quieted.synced.synced.last().outcome).isEqualTo("unneeded")
        assertThat(quieted.synced.synced.last().trigger).isEqualTo("app/build.gradle changed since it was synced")
    }

    @Test
    fun `the next sync log omits a skipped sync as its predecessor`() {
        val quieted = Quieted(temporary)
        val before = quieted.script.readText()
        val other = linkedTo(temporary.resolve("other"), quieted.synced.main)
        quieted.synced.report(other.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        quieted.write("// changed\n", ago = 0)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        quieted.write(before, ago = 0)
        quieted.pass(2_000)
        quieted.later.runNext()
        await { quieted.synced.synced.any { it.outcome == "unneeded" } }

        quieted.wirings.need(other, SOURCE)
        quieted.wirings.settle(other, SOURCE, SYNC_LIMIT)
        await { quieted.wirings.underWay() == 0 }

        val asked = quieted.logged.single { it.startsWith("sync of ${other.root} . asked for: ") }
        assertThat(asked).isEqualTo("sync of ${other.root} . asked for: its build logic has no synced model")
        assertThat(quieted.wirings.outdated(other, SOURCE)).isEmpty()
    }

    @Test
    fun `starts a sync after five quiet periods even if writes continue`() {
        val quieted = Quieted(temporary)

        quieted.write("// changed 0\n", ago = 0)
        quieted.wirings.need(quieted.synced.worktree, SOURCE)
        for (turn in 1..5) {
            quieted.pass(2_000)
            quieted.write("// changed $turn\n", ago = 0)
            quieted.later.runNext()
        }
        quieted.wirings.settle(quieted.synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(quieted.later.delays.size).isEqualTo(5)
        assertThat(quieted.runs()).isEqualTo(2)
        assertThat(quieted.wirings.outdated(quieted.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `immediately retries a sync once if Gradle returns a model from before a build script edit`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        val script = synced.main.resolve("app/build.gradle")
        val before = apiSha256(script.readBytes())
        val late = AtomicInteger()
        val runner =
            SyncRunner { command, directory, output, limit, stop ->
                val read = if (late.getAndDecrement() > 0) before else apiSha256(script.readBytes())
                val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "read": "$read", "sections": {}}"""
                synced.report(synced.main, rootProject, app, emptyMap())
                GradleProcess.run(command, directory, output, limit, stop)
            }
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(runner, Instant::now, logged::add)
        wirings.sync(synced.worktree)

        script.writeText("// changed once\n")
        late.set(1)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val once = synced.runs(synced.main)
        val caughtUp = wirings.outdated(synced.worktree, SOURCE)
        script.writeText("// changed twice\n")
        late.set(Int.MAX_VALUE)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(once).isEqualTo(3)
        assertThat(caughtUp).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(5)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).containsExactly("" to "app/build.gradle changed since it was synced")
        assertThat(logged.count { " is run again at once, this once: Gradle answered from before a build script changed" in it }).isEqualTo(2)
    }

    @Test
    fun `rereads unwatched build logic and starts a sync for edits just after the first read`() {
        val synced = SyncedRepository(temporary)
        synced.fresh = Duration.ofHours(1)
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = wirings.outdated(synced.worktree, SOURCE)

        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(before).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `a relevant file triggers a sync when rereading a script catches an edit just after the first read`() {
        val synced = SyncedRepository(temporary)
        synced.fresh = Duration.ofHours(1)
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(GradleProcess, Instant::now, logged::add)
        wirings.sync(synced.worktree)
        val before = wirings.outdated(synced.worktree, SOURCE)

        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(before).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(logged.single { " was written since it was last read" in it })
            .isEqualTo("app/build.gradle of ${synced.main} was written since it was last read, and is read again for $SOURCE")
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `a log failure on rereading a script leaves the caller unaffected and the relevant file triggers sync`() {
        val synced = SyncedRepository(temporary)
        synced.fresh = Duration.ofHours(1)
        val wirings =
            synced.wirings(GradleProcess, Instant::now) { line ->
                if (" was written since it was last read" in line) {
                    throw IOException("the log cannot be written")
                }
            }
        wirings.sync(synced.worktree)
        val before = wirings.outdated(synced.worktree, SOURCE)

        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        val thrown = runCatching { wirings.need(synced.worktree, SOURCE) }.exceptionOrNull()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(before).isEmpty()
        assertThat(thrown).isNull()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `if the file still needs a sync, retries once on a different route then waits for input changes`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        val app = { sets: String -> """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sets": [$sets], "sections": {}}""" }
        synced.report(synced.main, rootProject, app("\"main\""), emptyMap())
        val added = "app/src/extra/kotlin/B.kt"
        synced.main.resolve(added).also { it.parent.createDirectories() }.writeText("class B")
        val another = AtomicBoolean(true)
        val runner =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    GradleProcess.run(command, directory, output, limit, stop)

                override fun unsatisfied(build: Path): Boolean =
                    another.getAndSet(false)
            }
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(runner, Instant::now, logged::add)
        wirings.sync(synced.worktree)

        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)
        val left = synced.runs(synced.main)
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)
        val leftAlone = synced.runs(synced.main)
        synced.report(synced.main, rootProject, app("\"extra\", \"main\""), emptyMap())
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)
        val satisfied = wirings.outdated(synced.worktree, added)
        another.set(true)
        synced.report(synced.main, rootProject, app("\"main\""), emptyMap())
        synced.main.resolve("app/build.gradle").writeText("// changed again\n")
        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)

        assertThat(left).isEqualTo(3)
        assertThat(leftAlone).isEqualTo(4)
        assertThat(satisfied).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(7)
        assertThat(
            logged.count {
                " is run again at once, this once: the model it stored still gives $added a reason to sync, and it is synced another way next" in
                    it
            }
        ).isEqualTo(2)
        assertThat(logged.filter { " is not asked for again: " in it }).hasSize(1)
    }

    @Test
    fun `notifies the runner only if the requested file still needs a sync`() {
        val synced = SyncedRepository(temporary)
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": {}}"""
        val app = { sets: String -> """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sets": [$sets], "sections": {}}""" }
        synced.report(synced.main, rootProject, app("\"main\""), emptyMap())
        val added = "app/src/extra/kotlin/B.kt"
        synced.main.resolve(added).also { it.parent.createDirectories() }.writeText("class B")
        val told = mutableListOf<Path>()
        val runner =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    GradleProcess.run(command, directory, output, limit, stop)

                override fun unsatisfied(build: Path): Boolean {
                    told.add(build)
                    return false
                }
            }
        val logged = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(runner, Instant::now, logged::add)
        wirings.sync(synced.worktree)

        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)
        val after = told.toList()
        synced.report(synced.main, rootProject, app("\"extra\", \"main\""), emptyMap())
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, added)
        wirings.settle(synced.worktree, added, SYNC_LIMIT)

        assertThat(after).containsExactly(synced.main)
        assertThat(logged.single { " stored a model that still gives " in it }).contains(" still gives $added a reason to sync: ")
        assertThat(told).containsExactly(synced.main)
        assertThat(wirings.outdated(synced.worktree, added)).isEmpty()
    }

    @Test
    fun `concurrent requests for relevant files share one sync`() {
        val synced = SyncedRepository(temporary)
        val wirings = synced.wirings()
        wirings.of(synced.worktree)
        val together = CountDownLatch(1)
        val asking =
            (1..16).map {
                Thread.ofPlatform().start {
                    together.await()
                    wirings.need(synced.worktree, SOURCE)
                }
            }

        together.countDown()
        asking.forEach { it.join() }
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        await { wirings.underWay() == 0 }

        assertThat(synced.models()).hasSize(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `after model storage the sync stays active until it ends but the requested file stops waiting`() {
        val synced = SyncedRepository(temporary)
        val stored = CountDownLatch(1)
        val ending = CountDownLatch(1)
        val wirings =
            synced.wirings(GradleProcess, Instant::now) { line ->
                if (" projects in " in line) {
                    stored.countDown()
                    ending.await()
                }
            }

        wirings.need(synced.worktree, SOURCE)
        val reached = stored.await(2, TimeUnit.MINUTES)
        val waited = wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val under = wirings.underWay()
        ending.countDown()
        await { wirings.underWay() == 0 }

        assertThat(reached).isTrue()
        assertThat(waited).isFalse()
        assertThat(under).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `skips a late request based on a missing model if a sync has since stored one`() {
        val synced = SyncedRepository(temporary)
        val reading = CountDownLatch(1)
        val read = CountDownLatch(1)
        val held = AtomicBoolean()
        synced.asked = { root, arguments ->
            if (Thread.currentThread().name == "late" && "--cached" in arguments && held.compareAndSet(false, true)) {
                reading.countDown()
                read.await()
            }
            gitOutput(root, arguments)
        }
        val wirings = synced.wirings()
        wirings.of(synced.worktree)

        val late = Thread.ofPlatform().name("late").start { wirings.need(synced.worktree, SOURCE) }
        val reached = reading.await(2, TimeUnit.MINUTES)
        wirings.need(synced.worktree, SOURCE)
        await { wirings.underWay() == 0 }
        read.countDown()
        late.join()
        val settled = wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        await { wirings.underWay() == 0 }

        assertThat(reached).isTrue()
        assertThat(settled).isFalse()
        assertThat(synced.synced.map { it.outcome }).containsExactly("stored", "unneeded").inOrder()
        assertThat(synced.models()).hasSize(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `skips the git build logic lookup when there is no cached model`() {
        val synced = SyncedRepository(temporary)
        synced.wirings().sync(synced.worktree)
        val nested = (1..3).map { "samples/sample$it" }
        nested.forEach { synced.main.resolve(it).createDirectories().resolve("settings.gradle").writeText("") }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "nested")
        val asked = CopyOnWriteArrayList<List<String>>()
        synced.asked = { root, arguments -> gitOutput(root, arguments.also { asked += it }) }
        val wirings = synced.wirings()

        val wiring = wirings.of(synced.worktree)
        val described = wirings.describe(synced.worktree)

        assertThat(wiring.unsynced).containsExactlyElementsIn(nested)
        assertThat(described.filter { it.startsWith("samples/") }).containsExactlyElementsIn(nested.map { "$it: not synced" })
        assertThat(asked.filter { "--others" in it }).isNotEmpty()
        assertThat(asked.filter { "--others" in it }.flatten().filter { it.startsWith("samples/") }).isEmpty()
    }

    @Test
    fun `skips nested builds with their own wrapper`() {
        val synced = SyncedRepository(temporary)
        val nested = synced.main.resolve("other").createDirectories()
        nested.resolve("settings.gradle").writeText("")
        nested.resolve("gradlew").writeText(GRADLE_STAND_IN)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "nested")

        assertThat(synced.wirings().describe(synced.worktree).map { it.substringBefore(':') }).containsExactly(".")
    }

    @Test
    fun `reports a sync only in its worktree and only while Gradle runs`() {
        val synced = SyncedRepository(temporary)
        val other = linkedTo(temporary.resolve("other"), synced.main)
        val during = mutableListOf<Boolean>()
        lateinit var wirings: Wirings
        val syncing =
            SyncRunner { command, directory, output, limit, stop ->
                during += listOf(wirings.running(synced.worktree), wirings.running(other))
                GradleProcess.run(command, directory, output, limit, stop)
            }
        wirings = synced.wirings(syncing, Instant::now) {}

        val before = wirings.running(synced.worktree)
        wirings.sync(synced.worktree)

        assertThat(before).isFalse()
        assertThat(during.distinct()).containsExactly(true, false).inOrder()
        assertThat(wirings.running(synced.worktree)).isFalse()
    }

    @Test
    fun `logs the summary of earlier classpath reads after sync only if one is available`() {
        val synced = SyncedRepository(temporary)
        val log = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings({ _, _, _, _, _ -> 1 }, Instant::now) { log += it }
        val said = mutableListOf<String?>("classpaths read hold the classes of 2 source sets", null)
        wirings.tally = { said.removeFirst() }

        wirings.sync(synced.worktree)
        wirings.sync(synced.worktree)

        val told = log.single { "classpaths read" in it }
        assertThat(told).startsWith("before the sync of ${synced.worktree.root} ")
        assertThat(told).endsWith(", classpaths read hold the classes of 2 source sets")
    }
}
