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

package com.toasttab.entangler.incremental

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.SyncRoute
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.workspace.Routed
import com.toasttab.entangler.workspace.SyncRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText

private val LIMIT = Duration.ofMinutes(20)
private const val SEED = 7L
private const val EVERY = 2
private const val APP = """{"path":":app","read":"bb","plugins":["java"]}"""

class DrawnSyncTest(
    @TempDir temporary: Path
) {
    private val places = Places(temporary)
    private val build = places.build
    private val out = places.out
    private val output = places.base.resolve("printed")
    private val command =
        listOf("$build/gradlew", "-p", "$build", "entanglerModel", "-Dentangler.out=$out", "-Dentangler.root=$build", "-Dentangler.stamp=s")
    private val blocks = Blocks { SEED }
    private val toolingBlock = generateSequence(NOW) { it + BLOCK }.first { blocks.at(it).tooling }
    private val taskBlock = generateSequence(NOW) { it + BLOCK }.first { !blocks.at(it).tooling }
    private var now = toolingBlock
    private val logged = mutableListOf<String>()
    private val asked = mutableListOf<List<String>>()
    private var ran = 0
    private var exit = 0
    private var taskApp = APP
    private var taskTakes = Duration.ZERO
    private var daemonStarted = NOW - Duration.ofDays(1)
    private var fetch: () -> Map<String, String> = { answered() }
    private val task =
        SyncRunner { _, _, _, _, _ ->
            ran++
            now += taskTakes
            out.resolve("%.json").writeText(root("9.9.4", true))
            out.resolve("%app.json").writeText(taskApp)
            out.resolve(DAEMON_AGENT).writeText("1")
            out.resolve(DAEMON_FILE).writeText("88 ${daemonStarted.toEpochMilli()}")
            exit
        }
    private val models =
        ModelSource { _, arguments, _, _, _, _ ->
            asked += arguments
            fetch()
        }
    private val route = places.eligible(setting = SyncRoute.HALF)
    private val runner =
        IncrementalRunner(task, route, models, { now }, { _, _ -> }, blocks, { 2.5 }, EVERY, Suspects(places.base.resolve("asked")), logged::add)

    private fun answered(app: String = APP): Map<String, String> =
        mapOf(
            "project :" to root("9.9.4", true),
            "project :app" to app,
            "built :" to now.toEpochMilli().toString(),
            "built :app" to (now.toEpochMilli() - 1).toString(),
            "daemon" to "77",
            "daemon started" to (now.toEpochMilli() - 200_000).toString(),
        )

    private fun sync(stop: CompletableFuture<Unit> = CompletableFuture()): Routed {
        runner.run(command, build, output, LIMIT, stop)
        return runner.report(build) ?: error("the sync left no report")
    }

    @Test
    fun `runs each sync via the task or Tooling API selected for its starting block`() {
        now = taskBlock + Duration.ofSeconds(90)
        val byTask = sync()
        val tasks = ran
        now = toolingBlock + Duration.ofSeconds(30)
        output.writeText("Reusing configuration cache.\n")
        val byTooling = sync()

        assertThat(tasks).isEqualTo(1)
        assertThat(ran).isEqualTo(1)
        assertThat(asked).hasSize(1)
        assertThat(byTask.route).isEqualTo("the task")
        assertThat(byTask.drawn).isTrue()
        assertThat(byTask.forced).isNull()
        assertThat(byTask.block).isEqualTo(taskBlock.epochSecond / 1800)
        assertThat(byTask.blockRoute).isEqualTo("the task")
        assertThat(byTask.blockSeconds).isEqualTo(Duration.between(blocks.at(taskBlock).began, taskBlock).toSeconds() + 90)
        assertThat(byTask.load).isEqualTo(2.5)
        assertThat(byTask.daemon).isEqualTo(88)
        assertThat(byTask.daemonStartedForRequest).isFalse()
        assertThat(byTask.daemonAgeSeconds).isEqualTo(Duration.between(NOW - Duration.ofDays(1), taskBlock).toSeconds() + 90)
        assertThat(byTask.readAgain).isNull()
        assertThat(byTask.audited).isFalse()
        assertThat(byTooling.route).isEqualTo("the Tooling API")
        assertThat(byTooling.drawn).isTrue()
        assertThat(byTooling.blockRoute).isEqualTo("the Tooling API")
        assertThat(byTooling.block).isEqualTo(toolingBlock.epochSecond / 1800)
        assertThat(byTooling.readAgain).isEqualTo(1)
        assertThat(byTooling.reused).isEqualTo(1)
        assertThat(byTooling.gradleSaid).isEqualTo("Reusing configuration cache.")
        assertThat(byTooling.gradleSeconds).isEqualTo(0.0)
        assertThat(byTooling.daemon).isEqualTo(77)
        assertThat(byTooling.daemonStartedForRequest).isFalse()
        assertThat(byTooling.daemonAgeSeconds).isEqualTo(200)
        assertThat(byTooling.afresh).isFalse()
        assertThat(byTooling.first).isTrue()
        assertThat(byTooling.ownDaemon).isFalse()
        assertThat(byTooling.agent).isEqualTo("1")
        assertThat(byTask.first).isNull()
        assertThat(runner.report(build)).isNull()
    }

    @Test
    fun `flags daemons started after sync began as new and omits daemon info if the task reports none`() {
        now = taskBlock
        taskTakes = Duration.ofSeconds(40)
        daemonStarted = taskBlock + Duration.ofSeconds(5)
        val started = sync()
        val plain = SyncRunner { _, _, _, _, _ -> 1 }
        val unnamed =
            IncrementalRunner(plain, route, models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, EVERY, Suspects(places.base.resolve("asked")), logged::add)
        out.resolve(DAEMON_FILE).deleteExisting()
        unnamed.run(command, build, output, LIMIT, CompletableFuture())
        val nameless = unnamed.report(build)

        assertThat(started.gradleSeconds).isEqualTo(40.0)
        assertThat(started.daemonStartedForRequest).isTrue()
        assertThat(started.daemonAgeSeconds).isNull()
        assertThat(nameless?.route).isEqualTo("the task")
        assertThat(nameless?.daemon).isNull()
        assertThat(nameless?.daemonStartedForRequest).isNull()
    }

    @Test
    fun `a sync keeps its starting route across blocks while status shows the current route`() {
        now = blocks.at(toolingBlock).ends - Duration.ofSeconds(1)
        val began = now
        fetch = {
            now += BLOCK + BLOCK
            answered()
        }

        val ends = blocks.at(began).ends
        val taskAfter = generateSequence(ends) { it + BLOCK }.first { !blocks.at(it).tooling }
        val said = runner.routes().first()
        val routed = sync()

        assertThat(said)
            .isEqualTo(
                "syncs that begin before $ends go through the Tooling API where they could do either, as drawn for this 30 min; " +
                    "the next drawn the other way begin at ${blocks.at(taskAfter).began}"
            )
        assertThat(routed.route).isEqualTo("the Tooling API")
        assertThat(routed.block).isEqualTo(blocks.at(began).index)
        assertThat(routed.blockSeconds).isEqualTo(BLOCK.seconds - 1)
        now = taskBlock
        assertThat(runner.routes().first())
            .startsWith(
                "syncs that begin before ${blocks.at(taskBlock).ends} run the task where they could do either, as drawn for this 30 min; "
            )
        assertThat(
            IncrementalRunner(task, places.route(), models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, EVERY, Suspects(places.base.resolve("asked")), logged::add).routes().first()
        )
            .startsWith("the agent: ")
    }

    @Test
    fun `reports why a sync skips the draw in either block if only one route is available`() {
        val unknown = places.base.resolve("another")
        val other = command.map { if (it == "$build") "$unknown" else it }
        now = toolingBlock
        runner.run(other, unknown, output, LIMIT, CompletableFuture())
        val first = runner.report(unknown)
        fetch = { error("the daemon went away\nat some.Frame") }
        val fallback = sync()
        val kept = sync()
        val always =
            IncrementalRunner(task, places.eligible(), models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, EVERY, Suspects(places.base.resolve("asked")), logged::add)
        fetch = { answered() }
        always.run(command, build, output, LIMIT, CompletableFuture())
        val on = always.report(build)

        assertThat(first?.route).isEqualTo("the task")
        assertThat(first?.drawn).isFalse()
        assertThat(first?.forced).isEqualTo("no sync of this build has said whether Isolated Projects is active")
        assertThat(first?.blockRoute).isEqualTo("the Tooling API")
        assertThat(fallback.route).isEqualTo("the task after the Tooling API")
        assertThat(fallback.drawn).isFalse()
        assertThat(fallback.forced).isEqualTo("the Tooling API did not answer")
        assertThat(fallback.tooling).isEqualTo("java.lang.IllegalStateException: the daemon went away")
        assertThat(kept.route).isEqualTo("the task")
        assertThat(kept.drawn).isFalse()
        assertThat(kept.forced).contains("so the task runs until the worker restarts")
        assertThat(on?.route).isEqualTo("the Tooling API")
        assertThat(on?.drawn).isFalse()
        assertThat(on?.forced).isEqualTo("the route is on")
        assertThat(on?.block).isNull()
        assertThat(on?.blockRoute).isNull()
        assertThat(on?.blockSeconds).isNull()
    }

    @Test
    fun `refreshes suspect entries on the next Tooling API sync even after intervening task blocks`() {
        val stamps = { asked.map { arguments -> arguments.single { it.startsWith("-Dentangler.stamp=") }.substringAfter('=') } }
        sync()
        fetch = { throw StoppedException("stopped") }
        val stopped = sync(CompletableFuture.completedFuture(Unit))
        fetch = { answered() }
        now = taskBlock
        val between = sync()
        val again = sync()
        now = generateSequence(taskBlock) { it + BLOCK }.first { blocks.at(it).tooling }
        val afresh = sync()
        val after = sync()

        assertThat(stopped.route).isEqualTo("the Tooling API")
        assertThat(stopped.drawn).isTrue()
        assertThat(between.route).isEqualTo("the task")
        assertThat(between.drawn).isTrue()
        assertThat(between.afresh).isNull()
        assertThat(again.drawn).isTrue()
        assertThat(stamps()).containsExactly("s", "s", "s+1", "s+1").inOrder()
        assertThat(afresh.route).isEqualTo("the Tooling API")
        assertThat(afresh.afresh).isTrue()
        assertThat(afresh.drawn).isFalse()
        assertThat(afresh.forced)
            .isEqualTo("Gradle is asked afresh, after a sync through the Tooling API that was thrown away, stopped or changed nothing")
        assertThat(after.afresh).isFalse()
        assertThat(after.first).isFalse()
        assertThat(after.drawn).isTrue()
        assertThat(after.forced).isNull()
    }

    @Test
    fun `after restart the worker refreshes suspect entries and unfinished requests`() {
        val stamps = { asked.map { arguments -> arguments.single { it.startsWith("-Dentangler.stamp=") }.substringAfter('=') } }
        val later = {
            IncrementalRunner(task, route, models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, EVERY, Suspects(places.base.resolve("asked")), logged::add)
        }
        fetch = { throw StoppedException("stopped") }
        sync(CompletableFuture.completedFuture(Unit))
        fetch = { answered() }

        later().run(command, build, output, LIMIT, CompletableFuture())
        later().run(command, build, output, LIMIT, CompletableFuture())
        Suspects(places.base.resolve("asked")).asking(build, true)
        later().run(command, build, output, LIMIT, CompletableFuture())

        assertThat(stamps()).containsExactly("s", "s+1", "s+1", "s+2").inOrder()
    }

    @Test
    fun `reruns the task if the root reports a different Gradle or fails to confirm Isolated Projects`() {
        sync()
        fetch = { answered() + ("project :" to root("9.9.4", false)) }
        val off = sync()
        val relearned = places.route(SyncRoute.HALF).declined(build)
        places.reported("9.9.4", isolated = true)
        fetch = { answered() + ("project :" to root("9.9.5", true)) }
        route.learn(build, out, TASK_ROUTE, byTask = true)
        val other = sync()
        fetch = { answered() - "project :" }
        route.learn(build, out, TASK_ROUTE, byTask = true)
        val silent = sync()

        assertThat(off.route).isEqualTo("the task after the Tooling API")
        assertThat(off.tooling).isEqualTo("Gradle answered otherwise than the build was known: Isolated Projects is not active in the build")
        assertThat(relearned).isNull()
        assertThat(other.tooling).isEqualTo("Gradle answered otherwise than the build was known: the build runs Gradle 9.9.5, not 9.9.4")
        assertThat(silent.tooling).endsWith("the root project's model does not say whether Isolated Projects is active")
        assertThat(logged.count { "so the task runs and says what the build is" in it }).isEqualTo(3)
        assertThat(out.resolve("%app.json").readText()).isEqualTo(taskApp)
    }

    @Test
    fun `verification failures report the project and field without values`() {
        val script = build.file("lib/build.gradle.kts", "plugins { java }")
        script.setLastModifiedTime(FileTime.from(now - Duration.ofSeconds(1)))
        fetch = {
            answered() +
                ("project :lib" to """{"path":":lib","dir":"lib","script":"lib/build.gradle.kts","read":"${sha256(ByteArray(0))}","sets":[]}""")
        }

        val discarded = sync()

        assertThat(discarded.route).isEqualTo("the task after the Tooling API")
        assertThat(discarded.discardedProject).isEqualTo(":lib")
        assertThat(discarded.discardedFact).isEqualTo("$script changed")
        assertThat(discarded.tooling).isNull()
        assertThat(discarded.drawn).isFalse()
    }

    @Test
    fun `every second Tooling API result matches a task sync of the same state and the task models stay`() {
        val first = sync()
        taskTakes = Duration.ofSeconds(50)
        val second = sync()
        val third = sync()

        assertThat(AUDIT_EVERY).isEqualTo(10)
        assertThat(first.audited).isFalse()
        assertThat(first.audit).isNull()
        assertThat(second.audited).isTrue()
        assertThat(second.audit).isEqualTo("identical")
        assertThat(second.auditSeconds).isEqualTo(50.0)
        assertThat(second.gradleSeconds).isEqualTo(0.0)
        assertThat(second.differs).isNull()
        assertThat(second.route).isEqualTo("the Tooling API")
        assertThat(second.drawn).isTrue()
        assertThat(third.audited).isFalse()
        assertThat(ran).isEqualTo(1)
        assertThat(out.resolve(DAEMON_FILE).exists()).isTrue()
        assertThat(logged.filter { "differs" in it }).isEmpty()
        assertThat(route.describe().last()).contains("last synced by the Tooling API at ")
    }

    @Test
    fun `logs audit mismatches by project and field in both logs and keeps the task models`() {
        taskApp = """{"path":":app","read":"bb","plugins":["java","hidden"]}"""
        sync()

        val audited = sync()

        assertThat(audited.audit).isEqualTo("different")
        assertThat(audited.differs).containsExactly(":app", listOf("plugins"))
        assertThat(audited.reordered).isNull()
        assertThat(out.resolve("%app.json").readText()).isEqualTo(taskApp)
        assertThat(logged.last())
            .isEqualTo("sync of $build through the Tooling API differs from the task sync of the same in 1 projects: :app in plugins")
        assertThat(sync().audited).isFalse()
    }

    @Test
    fun `reports order-only audit differences separately in the sync entry and log`() {
        taskApp = """{"plugins":["java"],"read":"bb","path":":app"}"""
        val ordered = """{"path":":app","read":"bb","plugins":["java","kotlin"]}"""
        fetch = { answered(ordered) }
        sync()
        taskApp = """{"path":":app","read":"bb","plugins":["kotlin","java"]}"""

        val audited = sync()

        assertThat(audited.audit).isEqualTo("reordered")
        assertThat(audited.reordered).containsExactly(":app", listOf("plugins"))
        assertThat(audited.differs).isNull()
        assertThat(logged.last())
            .isEqualTo(
                "sync of $build through the Tooling API is in another order than the task sync of the same in 1 projects: :app in plugins"
            )
        assertThat(sync().audited).isFalse()
    }

    @Test
    fun `a script edit between syncs makes the audit inconclusive and the next sync gets audited instead`() {
        taskApp = """{"path":":app","read":"cc","plugins":["java","kotlin"]}"""
        sync()

        val inconclusive = sync()
        taskApp = APP
        val next = sync()

        assertThat(inconclusive.audit).isEqualTo("inconclusive")
        assertThat(inconclusive.audited).isTrue()
        assertThat(inconclusive.differs).isNull()
        assertThat(logged.filter { "differs" in it }).isEmpty()
        assertThat(next.audit).isEqualTo("identical")
        assertThat(ran).isEqualTo(2)
    }

    @Test
    fun `a failed, unavailable or stopped audit task leaves the audit inconclusive and keeps Tooling API models`() {
        sync()
        exit = 1
        val failed = sync()
        exit = 0
        val stop = CompletableFuture<Unit>()
        val stopping = SyncRunner { _, _, _, _, _ -> 0.also { stop.complete(Unit) } }
        val stopper =
            IncrementalRunner(stopping, route, models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, 1, Suspects(places.base.resolve("asked")), logged::add)
        stopper.run(command, build, output, LIMIT, stop)
        val stopped = stopper.report(build)
        val broken =
            IncrementalRunner({ _, _, _, _, _ ->
                error("no Gradle")
            }, route, models, { now }, { _, _ -> }, blocks, { 0.0 }, 1, Suspects(places.base.resolve("asked")), logged::add)
        broken.run(command, build, output, LIMIT, CompletableFuture())

        assertThat(failed.audit).isEqualTo("inconclusive")
        assertThat(stopped?.audit).isEqualTo("inconclusive")
        assertThat(broken.report(build)?.audit).isEqualTo("inconclusive")
        assertThat(out.resolve("%app.json").readText()).isEqualTo(APP)
        assertThat(out.resolve(DAEMON_FILE).exists()).isFalse()
        assertThat(sync().audit).isEqualTo("identical")
    }

    @Test
    fun `route on disables audits`() {
        val always =
            IncrementalRunner(task, places.eligible(), models, {
                now
            }, { _, _ -> }, blocks, { 0.0 }, 1, Suspects(places.base.resolve("asked")), logged::add)

        always.run(command, build, output, LIMIT, CompletableFuture())

        assertThat(always.report(build)?.audited).isFalse()
        assertThat(ran).isEqualTo(0)
    }
}
