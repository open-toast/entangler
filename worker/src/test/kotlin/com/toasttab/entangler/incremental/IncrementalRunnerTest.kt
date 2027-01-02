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
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.workspace.SyncRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText

private val LIMIT = Duration.ofMinutes(20)
private const val SEED = 7L
private const val LOAD = 1.5
private const val EVERY = 2

class IncrementalRunnerTest(
    @TempDir temporary: Path
) {
    private val places = Places(temporary)
    private val build = places.build
    private val out = places.out
    private val output = places.base.resolve("printed")
    private val command =
        listOf(
            "$build/gradlew",
            "-p",
            "$build",
            "-I",
            "model.init.gradle",
            "entanglerModel",
            "-Dentangler.out=$out",
            "-Dentangler.root=$build",
            "-Dentangler.stamp=s",
            "-q",
        )
    private val logged = mutableListOf<String>()
    private val shared = "sync of $build is asked of the Tooling API, on the build's Gradle daemons"
    private val asked = mutableListOf<List<String>>()
    private val own = mutableListOf<Boolean>()
    private val measured = mutableListOf<String>()
    private var exit = 0
    private var ran = 0
    private var marker: String? = "1"
    private var fetch: () -> Map<String, String> = {
        mapOf(
            "project :" to root("9.9.4", true),
            "project :app" to "{}",
            "shared steps/one" to "[]",
        ) + ANSWERED
    }
    private val task =
        SyncRunner { _, _, _, _, _ ->
            ran++
            out.resolve("%.json").writeText(root("9.9.4", true))
            out.resolve(DAEMON_AGENT).writeText(marker.orEmpty())
            exit
        }
    private val models =
        ModelSource { _, arguments, _, _, _, itsOwn ->
            asked += arguments
            own += itsOwn
            fetch()
        }

    private fun runner(route: Route): IncrementalRunner =
        IncrementalRunner(task, route, models, {
            NOW
        }, { series, _ -> measured += series }, Blocks { SEED }, { LOAD }, EVERY, Suspects(places.base.resolve("asked")), logged::add)

    private fun run(runner: IncrementalRunner, stop: CompletableFuture<Unit> = CompletableFuture()): Int =
        runner.run(command, build, output, LIMIT, stop)

    private fun lib(script: String, held: String): Map<String, String> =
        mapOf(
            "project :" to root("9.9.4", true),
            "project :lib" to """{"path":":lib","dir":"lib","script":"$script","read":"${sha256(held.toByteArray())}","sets":[]}""",
        )

    private fun written(path: String, text: String, age: Duration): Path =
        build.file(path, text).also { it.setLastModifiedTime(FileTime.from(NOW - age)) }

    @Test
    fun `eligible Tooling API syncs use the task's arguments and produce the same model layout`() {
        val route = places.eligible()

        assertThat(run(runner(route))).isEqualTo(0)

        assertThat(ran).isEqualTo(0)
        assertThat(
            asked.single()
        ).containsExactly("-I", "model.init.gradle", "-Dentangler.out=$out", "-Dentangler.root=$build", "-Dentangler.stamp=s", "-q").inOrder()
        assertThat(own).containsExactly(false)
        assertThat(out.resolve("%.json").readText()).isEqualTo(root("9.9.4", true))
        assertThat(out.resolve("%app.json").readText()).isEqualTo("{}")
        assertThat(out.resolve("shared/steps/one.json").readText()).isEqualTo("[]")
        assertThat(route.describe().last())
            .isEqualTo("sync of $build: last synced by the Tooling API at $NOW, next by the Tooling API on the build's Gradle daemons")
        assertThat(logged)
            .containsExactly(
                shared,
                "sync of $build through the Tooling API: Gradle daemon 77, up 3 min before it, answered in 0 ms, " +
                    "having read 1 of 2 projects again and returned 1 from its cache; the models were written in 0 ms; " +
                    "Gradle said: nothing of its cache",
            )
            .inOrder()
    }

    @Test
    fun `logs Gradle's configuration cache output with the sync`() {
        val runner = runner(places.eligible())
        output.writeText("Reusing configuration cache.\nsome other line\nConfiguration cache entry reused.\n")

        assertThat(run(runner)).isEqualTo(0)

        assertThat(logged.last()).endsWith("Gradle said: Reusing configuration cache.; Configuration cache entry reused.")
    }

    @Test
    fun `the first sync runs the task and the next uses the build daemon if the task reported the agent`() {
        places.agent("9.9.4")
        val runner = runner(places.route())

        assertThat(run(runner)).isEqualTo(0)
        assertThat(asked).isEmpty()
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(own).containsExactly(false)
        assertThat(runner.routes().last()).endsWith("next by the Tooling API on the build's Gradle daemons")
        assertThat(measured).containsExactly("sync µs|the task", "sync µs|the Tooling API").inOrder()
        assertThat(runner.last(build)).isEqualTo("the Tooling API, 1 of 2 projects read again")
        assertThat(runner.last(build.resolveSibling("another"))).isNull()
    }

    @Test
    fun `later syncs use the worker's own daemon when the build's daemons lack the agent`() {
        places.agent("9.9.4")
        marker = null
        val runner = runner(places.route())

        repeat(3) { assertThat(run(runner)).isEqualTo(0) }

        assertThat(ran).isEqualTo(1)
        assertThat(own).containsExactly(true, true)
        assertThat(logged.filter { "is asked" in it }.toSet())
            .containsExactly("sync of $build is asked of the Tooling API, on a Gradle daemon of its own")
        assertThat(runner.routes().last()).contains("next by the Tooling API on its own Gradle daemon, beside the build's: add -javaagent:")
    }

    @Test
    fun `a failed task sync leaves the route unchanged`() {
        places.agent("9.9.4")
        val runner = runner(places.route())
        exit = 1

        assertThat(run(runner)).isEqualTo(1)

        assertThat(runner.routes()).hasSize(1)
    }

    @Test
    fun `after the Tooling API and task both fail, resumes Tooling API syncs only once the task succeeds`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { throw IllegalStateException("A problem occurred configuring project ':app'.") }
        exit = 1

        val failed = run(runner)
        val declined = route.declined(build)
        exit = 0
        val mended = run(runner)
        val after = route.declined(build)
        fetch = { mapOf("project :" to root("9.9.4", true)) + ANSWERED }
        val again = run(runner)

        val cause = "java.lang.IllegalStateException: A problem occurred configuring project ':app'."
        assertThat(failed).isEqualTo(1)
        assertThat(declined)
            .isEqualTo(
                "a sync through the Tooling API failed at $NOW ($cause) and the task sync after it failed as well, so the task runs " +
                    "until one goes through"
            )
        assertThat(mended).isEqualTo(0)
        assertThat(after).isNull()
        assertThat(again).isEqualTo(0)
        assertThat(ran).isEqualTo(2)
        assertThat(asked).hasSize(2)
        assertThat(logged.take(3))
            .containsExactly(
                shared,
                "sync of $build through the Tooling API failed, so the task runs: $cause",
                "sync of $build failed by the task as well, so its failure through the Tooling API is held against that route only " +
                    "until a sync by the task goes through",
            )
            .inOrder()
    }

    @Test
    fun `a failed Tooling API sync falls back to the task for this and all later syncs`() {
        val route = places.eligible()
        val runner = runner(route)
        out.resolve("%stale.json").writeText("{}")
        fetch = { throw IllegalStateException("could not run the action\nat a.B", IllegalStateException("Class X is private")) }

        assertThat(run(runner)).isEqualTo(0)
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(2)
        assertThat(asked).hasSize(1)
        assertThat(out.listDirectoryEntries().map { it.fileName.toString() }).containsExactly("%.json", "daemon-agent")
        val cause = "java.lang.IllegalStateException: could not run the action: java.lang.IllegalStateException: Class X is private"
        assertThat(logged).containsExactly(shared, "sync of $build through the Tooling API failed, so the task runs: $cause")
        assertThat(route.declined(build))
            .isEqualTo("a sync through the Tooling API failed at $NOW ($cause), so the task runs until the worker restarts")
        assertThat(measured).containsExactly("sync µs|the task after the Tooling API", "sync µs|the task").inOrder()
        assertThat(route.describe().last()).startsWith("sync of $build: last synced by the task at")
    }

    @Test
    fun `falls back to the task on Tooling API errors including class loading errors`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { throw NoClassDefFoundError("org/gradle/tooling/Gone") }

        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(runner.last(build)).isEqualTo("the task after the Tooling API")
        assertThat(route.declined(build)).contains("java.lang.NoClassDefFoundError: org/gradle/tooling/Gone")
    }

    @Test
    fun `uses the task if the sync route is unknown`() {
        places.agent("9.9.4")
        places.reported("9.9.4", isolated = true)
        var readable = true
        val route =
            Route({
                SyncRoute.ON
            }, false, places.agent, places.kept, places.userHome, { if (readable) "" else error("the disk cannot be read") }) { NOW }
        route.learn(build, out, TASK_ROUTE, byTask = true)
        val runner = runner(route)
        readable = false

        assertThat(run(runner)).isEqualTo(0)
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(2)
        assertThat(asked).isEmpty()
        assertThat(
            logged.single()
        ).startsWith("sync of $build through the Tooling API failed, so the task runs: java.lang.IllegalStateException")
    }

    @Test
    fun `records the task fallback timing even if it times out after a Tooling API failure`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { error("no") }
        exit = TIMED_OUT

        assertThat(run(runner)).isEqualTo(TIMED_OUT)

        assertThat(measured).containsExactly("sync µs|the task after the Tooling API")
    }

    @Test
    fun `falls back to the task on a missing worker marker and uses its report to pick the next route`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { throw IllegalStateException("The supplied build action failed", IllegalStateException(UNMARKED + "0")) }
        marker = "0"

        assertThat(run(runner)).isEqualTo(0)
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(2)
        assertThat(own).containsExactly(false)
        assertThat(logged)
            .containsExactly(shared, "the Gradle daemon that answered for $build is not marked by this worker's agent, so the task runs")
            .inOrder()
        assertThat(route.declined(build)).startsWith("the build's Gradle daemons load revision 0 of the agent")
        assertThat(runner.last(build)).isEqualTo("the task")
    }

    @Test
    fun `shows the sync route and elapsed time only while the sync runs`() {
        val route = places.eligible()
        var now = NOW
        var during = emptyList<String>()
        lateinit var runner: IncrementalRunner
        val watched =
            ModelSource { _, _, _, _, _, _ ->
                now += Duration.ofSeconds(90)
                during = runner.routes()
                error("no")
            }
        var duringTask = emptyList<String>()
        val slow =
            SyncRunner { _, _, _, _, _ ->
                now += Duration.ofSeconds(30)
                duringTask = runner.routes()
                error("the task could not start")
            }
        runner =
            IncrementalRunner(slow, route, watched, {
                now
            }, { _, _ -> }, Blocks { SEED }, { LOAD }, EVERY, Suspects(places.base.resolve("asked")), logged::add)

        assertThrows<IllegalStateException> { run(runner) }

        assertThat(during.last()).isEqualTo("sync of $build: under way for 90 s, by the Tooling API on the build's Gradle daemons")
        assertThat(duringTask.last()).isEqualTo("sync of $build: under way for 120 s, by the task after the Tooling API")
        assertThat(runner.routes().filter { "under way" in it }).isEmpty()
    }

    @Test
    fun `sync fails if the worker's own daemon replies without the agent`() {
        val route = places.eligible(marker = null)
        fetch = { throw IllegalStateException(UNMARKED + "null") }

        assertThat(run(runner(route))).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(own).containsExactly(true)
        assertThat(route.declined(build)).contains("so the task runs until the worker restarts")
    }

    @Test
    fun `drops stale build script models and runs the task, sticking with it after two in a row`() {
        val route = places.eligible()
        val runner = runner(route)
        val script = written("lib/build.gradle.kts", "plugins { java }", Duration.ofSeconds(1))
        fetch = { lib("lib/build.gradle.kts", "") }
        val cause = "Gradle returned the model of :lib from before $script changed"

        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(out.resolve("%lib.json").exists()).isFalse()
        assertThat(logged).containsExactly(shared, "sync of $build through the Tooling API is thrown away, so the task runs this once: $cause")
        assertThat(route.declined(build)).isNull()
        assertThat(runner.last(build)).isEqualTo("the task after the Tooling API")

        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(2)
        assertThat(logged.last()).isEqualTo("sync of $build through the Tooling API failed, so the task runs: $cause")
        assertThat(route.declined(build)).contains(cause)
    }

    @Test
    fun `a successful sync resets the count of consecutive stale build script models`() {
        val route = places.eligible()
        val runner = runner(route)
        written("lib/build.gradle.kts", "plugins { java }", Duration.ofSeconds(1))
        val behind = { lib("lib/build.gradle.kts", "") }
        val current = { lib("lib/build.gradle.kts", "plugins { java }") }

        listOf(behind, current, behind).forEach {
            fetch = it
            assertThat(run(runner)).isEqualTo(0)
        }

        assertThat(ran).isEqualTo(2)
        assertThat(route.declined(build)).isNull()
    }

    @Test
    fun `keeps models if the script matches, was written since sync began or is unspecified`() {
        val route = places.eligible()
        val runner = runner(route)
        written("lib/build.gradle.kts", "plugins { java }", Duration.ofSeconds(1))
        written("late/build \"it\".gradle.kts", "plugins { java }", Duration.ofSeconds(-1))
        val kept =
            lib("lib/build.gradle.kts", "plugins { java }") +
                mapOf("project :late" to lib("late/build \\\"it\\\".gradle.kts", "").getValue("project :lib"))
        fetch = { kept + mapOf("project :bare" to """{"path":":bare","script":null,"read":null}""") }

        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(0)
        assertThat(logged.first()).isEqualTo(shared)
        assertThat(logged.last()).contains("Gradle daemon null, started for this request, answered")
        assertThat(logged.last()).contains("having read 0 of 0 projects again")
        assertThat(
            out.listDirectoryEntries().map {
                it.fileName.toString()
            }
        ).containsExactly("%.json", "daemon-agent", "%lib.json", "%late.json", "%bare.json")
    }

    @Test
    fun `falls back to the task on timeout and retries the Tooling API after 30 minutes`() {
        val route = places.eligible()
        var now = NOW
        val timed = Route({ SyncRoute.ON }, false, places.agent, places.kept, places.userHome, { "" }) { now }
        timed.learn(build, out, TASK_ROUTE, byTask = true)
        val runner =
            IncrementalRunner(task, timed, models, {
                now
            }, { _, _ -> }, Blocks { SEED }, { LOAD }, EVERY, Suspects(places.base.resolve("asked")), logged::add)
        fetch = { throw StoppedException("took longer than 1200 s") }

        assertThat(run(runner)).isEqualTo(0)
        fetch = { mapOf("project :" to root("9.9.4", true)) }
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(2)
        assertThat(asked).hasSize(1)
        assertThat(logged[1]).endsWith("StoppedException: took longer than 1200 s, so the task runs for 30 min")
        assertThat(timed.declined(build))
            .isEqualTo("a sync through the Tooling API took longer than its limit, so the task runs until ${NOW + Duration.ofMinutes(30)}")
        assertThat(route.declined(build)).isNull()

        now += Duration.ofMinutes(30)
        assertThat(timed.declined(build)).isNull()
        assertThat(run(runner)).isEqualTo(0)
        assertThat(asked).hasSize(2)
    }

    @Test
    fun `drops the model and runs the task if source directories differ from disk`() {
        val route = places.eligible()
        val runner = runner(route)
        build.resolve("lib/src/main").createDirectories()
        build.resolve("lib/src/test \"x\"").createDirectories()
        val model = { sets: String ->
            mapOf(
                "project :" to root("9.9.4", true),
                "project :lib" to """{"path":":lib","dir":"lib","script":null,"read":null,"sets":[$sets],"included":[]}""",
            )
        }
        fetch = { model(""""main"""") }

        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(out.resolve("%lib.json").exists()).isFalse()
        assertThat(logged.last())
            .isEqualTo(
                "sync of $build through the Tooling API is thrown away, so the task runs this once: Gradle returned the model of " +
                    ":lib from before $build/lib/src changed: it lists [main] and the checkout has [main, test \"x\"]"
            )

        fetch = { model(""""main","test \"x\""""") + mapOf("project :odd" to """{"path":":odd"}""", "project :bare" to """{"dir":"bare"}""") }
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(out.resolve("%lib.json").exists()).isTrue()
        assertThat(route.declined(build)).isNull()
    }

    @Test
    fun `changes the Gradle stamp after a discarded, stopped or ineffective sync`() {
        val runner = runner(places.eligible())
        val stamps = { asked.map { arguments -> arguments.single { it.startsWith("-Dentangler.stamp=") }.substringAfter('=') } }
        written("lib/build.gradle.kts", "plugins { java }", Duration.ofSeconds(1))
        val current = fetch

        run(runner)
        fetch = { lib("lib/build.gradle.kts", "") }
        run(runner)
        fetch = current
        run(runner)
        runner.unsatisfied(build)
        run(runner)
        run(runner)
        fetch = { throw StoppedException("stopped") }
        run(runner, CompletableFuture.completedFuture(Unit))
        fetch = current
        run(runner)

        assertThat(stamps()).containsExactly("s", "s", "s+1", "s+2", "s+2", "s+3").inOrder()
    }

    @Test
    fun `rereads affected projects with the same stamp if only build scripts changed during sync`() {
        val runner = runner(places.eligible())
        val named = { asked.last().filter { it.startsWith("-Dentangler.again.") || it.startsWith("-Dentangler.stamp=") } }
        val stopped = CompletableFuture.completedFuture(Unit)
        val current = fetch

        runner.interrupted(build, null)
        run(runner)
        val first = named()
        runner.interrupted(build, sortedSetOf(":lib"))
        run(runner)
        val changed = named()
        fetch = { throw StoppedException("stopped") }
        run(runner, stopped)
        runner.interrupted(build, sortedSetOf(":app", ":lib"))
        fetch = current
        run(runner)
        val again = named()
        fetch = { throw StoppedException("stopped") }
        run(runner, stopped)
        runner.interrupted(build, null)
        fetch = current
        run(runner)

        assertThat(first).containsExactly("-Dentangler.stamp=s")
        assertThat(changed).containsExactly("-Dentangler.stamp=s", "-Dentangler.again.:lib=1").inOrder()
        assertThat(again).containsExactly("-Dentangler.stamp=s", "-Dentangler.again.:app=1", "-Dentangler.again.:lib=2").inOrder()
        assertThat(named()).containsExactly("-Dentangler.stamp=s+1")
        assertThat(logged).contains(
            "sync of $build through the Tooling API ran while build scripts were written, so Gradle is asked to read 2 projects again next: :app, :lib"
        )
        assertThat(
            logged
        ).contains("sync of $build through the Tooling API ran while files it reads were written, so Gradle is asked afresh next")
        assertThat(runner.report(build)?.named).isEqualTo(0)
    }

    @Test
    fun `runs the task once if the Tooling API leaves the file unchanged, then resumes the Tooling API`() {
        val route = places.eligible()
        val runner = runner(route)

        val unsynced = runner.unsatisfied(build)
        assertThat(route.declined(build)).isNull()
        assertThat(run(runner)).isEqualTo(0)
        val afterTooling = runner.unsatisfied(build)

        assertThat(unsynced).isFalse()
        assertThat(afterTooling).isTrue()
        assertThat(route.declined(build))
            .isEqualTo("the last sync through the Tooling API left what it was asked for as it was, so the task runs once")
        assertThat(logged.last()).isEqualTo("sync of $build through the Tooling API left what it was asked for as it was, so the task runs next")
        assertThat(run(runner)).isEqualTo(0)
        val afterTask = runner.unsatisfied(build)
        assertThat(run(runner)).isEqualTo(0)

        assertThat(afterTask).isFalse()
        assertThat(ran).isEqualTo(1)
        assertThat(asked).hasSize(2)
        assertThat(route.declined(build)).isNull()
        assertThat(task.unsatisfied(build)).isFalse()
    }

    @Test
    fun `retries only the task after both sync methods fail until the task succeeds`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { error("no") }
        exit = 1

        assertThat(run(runner)).isEqualTo(1)
        assertThat(run(runner)).isEqualTo(1)
        exit = 0
        assertThat(run(runner)).isEqualTo(0)

        assertThat(asked).hasSize(1)
        assertThat(ran).isEqualTo(3)
        assertThat(measured)
            .containsExactly("sync µs|the task after the Tooling API", "sync µs|the task", "sync µs|the task")
            .inOrder()
        assertThat(route.declined(build)).isNull()
    }

    @Test
    fun `a stopped sync reports only its route without the previous sync's counts`() {
        val runner = runner(places.eligible())

        assertThat(run(runner)).isEqualTo(0)
        assertThat(runner.last(build)).isEqualTo("the Tooling API, 1 of 2 projects read again")
        fetch = { throw StoppedException("stopped") }
        assertThat(run(runner, CompletableFuture.completedFuture(Unit))).isEqualTo(TIMED_OUT)

        assertThat(runner.last(build)).isEqualTo("the Tooling API")
        assertThat(measured).containsExactly("sync µs|the Tooling API")
    }

    @Test
    fun `a stopped sync neither fails nor falls back to the task`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { throw StoppedException("stopped") }

        assertThat(run(runner, CompletableFuture.completedFuture(Unit))).isEqualTo(TIMED_OUT)

        assertThat(ran).isEqualTo(0)
        assertThat(logged).containsExactly(shared, "sync of $build through the Tooling API was stopped").inOrder()
        assertThat(route.declined(build)).isNull()
        assertThat(out.listDirectoryEntries()).isEmpty()
    }

    @Test
    fun `runs commands other than task syncs unchanged`() {
        val runner = runner(places.eligible())
        val others =
            listOf(
                command - "entanglerModel",
                command - "-Dentangler.out=$out",
                command - "-Dentangler.root=$build",
                command - "-p",
                listOf("gradlew", "entanglerModel", "-Dentangler.out=$out", "-Dentangler.root=$build", "-p"),
            )

        others.forEach { other -> assertThat(runner.run(other, build, output, LIMIT, CompletableFuture())).isEqualTo(0) }

        assertThat(ran).isEqualTo(others.size)
        assertThat(asked).isEmpty()
    }

    @Test
    fun `a task-only runner reports no builds`() {
        assertThat(task.routes()).isEmpty()
    }
}

internal fun Path.file(path: String, text: String): Path =
    resolve(path).also {
        it.parent.createDirectories()
        it.writeText(text)
    }

private val ANSWERED =
    mapOf(
        "built :" to NOW.toEpochMilli().toString(),
        "built :app" to (NOW.toEpochMilli() - 1).toString(),
        "daemon" to "77",
        "daemon started" to (NOW.toEpochMilli() - 200_000).toString()
    )
