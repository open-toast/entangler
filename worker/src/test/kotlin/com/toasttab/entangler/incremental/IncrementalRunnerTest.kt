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
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.workspace.SyncRunner
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val LIMIT = Duration.ofMinutes(20)

class IncrementalRunnerTest {
    private val places = Places()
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
            "-q",
        )
    private val logged = mutableListOf<String>()
    private val asked = mutableListOf<List<String>>()
    private var exit = 0
    private var ran = 0
    private var fetch: () -> Map<String, String> = { mapOf("project :" to ROOT, "project :app" to "{}", "shared steps/one" to "[]") }
    private val task =
        SyncRunner { _, _, _, _, _ ->
            ran++
            out.resolve("%.json").writeText(ROOT)
            exit
        }
    private val models =
        ModelSource { _, arguments, _, _, _ ->
            asked += arguments
            fetch()
        }

    private fun runner(route: Route): IncrementalRunner =
        IncrementalRunner(task, route, models, logged::add)

    private fun run(runner: IncrementalRunner, stop: CompletableFuture<Unit> = CompletableFuture()): Int =
        runner.run(command, build, output, LIMIT, stop)

    @Test
    fun `eligible Tooling API syncs use the task's arguments and produce the same model layout`() {
        val route = places.eligible()

        assertThat(run(runner(route))).isEqualTo(0)

        assertThat(ran).isEqualTo(0)
        assertThat(asked.single()).containsExactly("-I", "model.init.gradle", "-Dentangler.out=$out", "-Dentangler.root=$build", "-q").inOrder()
        assertThat(out.resolve("%.json").readText()).isEqualTo(ROOT)
        assertThat(out.resolve("%app.json").readText()).isEqualTo("{}")
        assertThat(out.resolve("shared/steps/one.json").readText()).isEqualTo("[]")
        assertThat(route.describe()).containsExactly("$build: last synced by the Tooling API at $NOW, next by the Tooling API")
    }

    @Test
    fun `the first sync runs the task and its report determines how the next sync runs`() {
        places.agent("9.9.4")
        places.record.writeText("7 active: Gradle 9.9.4\n")
        val runner = runner(places.route())

        assertThat(run(runner)).isEqualTo(0)
        assertThat(asked).isEmpty()
        assertThat(run(runner)).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(asked).hasSize(1)
        assertThat(runner.routes()).containsExactly("$build: last synced by the Tooling API at $NOW, next by the Tooling API")
    }

    @Test
    fun `a failed task sync leaves the route unchanged`() {
        places.agent("9.9.4")
        val runner = runner(places.route())
        exit = 1

        assertThat(run(runner)).isEqualTo(1)

        assertThat(runner.routes()).isEmpty()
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
        assertThat(out.listDirectoryEntries().map { it.fileName.toString() }).containsExactly("%.json")
        val cause = "java.lang.IllegalStateException: could not run the action: java.lang.IllegalStateException: Class X is private"
        assertThat(logged).containsExactly("sync of $build through the Tooling API failed, so the task runs: $cause")
        assertThat(
            route.declined(build)
        ).isEqualTo("a sync through the Tooling API failed at $NOW ($cause), so the task runs until the worker restarts")
    }

    @Test
    fun `discards models from a daemon with an inactive agent and runs the task`() {
        val route = places.eligible()
        places.record.writeText("7 active: Gradle 9.9.4\n7 unchanged a/B: its bytes are 1, not the known 2\n")

        assertThat(run(runner(route))).isEqualTo(0)

        assertThat(ran).isEqualTo(1)
        assertThat(out.resolve("%app.json").exists()).isFalse()
        assertThat(route.declined(build)).contains("the agent recorded: unchanged a/B")
    }

    @Test
    fun `a stopped sync neither fails nor falls back to the task`() {
        val route = places.eligible()
        val runner = runner(route)
        fetch = { throw StoppedException("stopped") }

        assertThat(run(runner, CompletableFuture.completedFuture(Unit))).isEqualTo(TIMED_OUT)

        assertThat(ran).isEqualTo(0)
        assertThat(logged).isEmpty()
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
                command - "-p",
                listOf("gradlew", "entanglerModel", "-Dentangler.out=$out", "-p"),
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

private const val ROOT = """{"path":":","gradle":{"version":"9.9.4","isolated":true}}"""

internal fun Path.file(path: String, text: String): Path =
    resolve(path).also {
        it.parent.createDirectories()
        it.writeText(text)
    }
