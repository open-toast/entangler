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
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.syncArguments
import org.gradle.tooling.GradleConnectionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk

private val LIMIT = Duration.ofMinutes(10)
private val GRACE = Duration.ofMinutes(1)

private val repository: Path = Path.of(System.getProperty("entangler.launcher")).parent.parent

private val agent: Path = Path.of(System.getProperty("entangler.agent"))

/** Keep the same record path across builds. It's part of the agent's JVM arguments, and Gradle only reuses a daemon whose arguments match. */
private val record: Path = Files.createTempDirectory("incremental-record").toRealPath().resolve("record")

private val daemon = ToolingModels(agent, record, "512m", Duration.ofMinutes(1), GRACE)

private class Build(
    isolated: Boolean
) {
    val root: Path = Files.createTempDirectory("incremental").toRealPath()
    val out: Path = root.resolveSibling("${root.fileName}-out")
    val output: Path = root.resolveSibling("${root.fileName}-printed")
    val logged = mutableListOf<String>()
    var tasks = 0
    var fetches = 0
    private val counted =
        SyncRunner { command, directory, output, limit, stop ->
            tasks++
            GradleProcess.run(command, directory, output, limit, stop)
        }
    val models =
        ModelSource { build, arguments, output, limit, stop ->
            fetches++
            daemon.fetch(build, arguments, output, limit, stop)
        }
    val route =
        Route(
            enabled = true,
            agent,
            record,
            root.resolveSibling("no-user-home"),
            { files -> files.joinToString("|") { if (it.exists()) it.readText() else "" } },
            Instant::now,
        )
    val runner = IncrementalRunner(counted, route, models, logged::add)

    init {
        listOf("gradlew", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties").forEach {
            Files.copy(repository.resolve(it), root.resolve(it).also { copy -> copy.parent.createDirectories() })
        }
        root.resolve("gradlew").toFile().setExecutable(true)
        root.file("settings.gradle.kts", "rootProject.name = \"fixture\"\ninclude(\"app\", \"lib\")\n")
        root.file("gradle.properties", if (isolated) "org.gradle.unsafe.isolated-projects=true\n" else "\n")
        root.file("app/build.gradle.kts", "plugins {\n    java\n}\n")
        root.file("lib/build.gradle.kts", "\n")
    }

    val command: List<String> =
        listOf(root.resolve("gradlew").toString(), "-p", root.toString()) +
            syncArguments(
                Path.of(System.getProperty("entangler.syncScript")),
                System.getProperty("entangler.syncLogic").split(File.pathSeparator).map(Path::of),
                out,
                root,
            ) +
            listOf("--no-scan", "--no-build-cache", "--console=plain", "-q", "--offline")

    @OptIn(ExperimentalPathApi::class)
    fun synced(runner: SyncRunner, stop: CompletableFuture<Unit> = CompletableFuture()): Map<String, String> {
        out.deleteRecursively()
        out.createDirectories()
        val exit = runner.run(command, root, output, LIMIT, stop)
        check(exit == 0) { "exit $exit: ${output.takeIf { it.exists() }?.readText()} $logged" }
        return out.walk().associate { it.relativeTo(out).toString() to it.readText() }
    }

    val arguments: List<String> = Asked.of(command)!!.arguments
}

class ToolingModelsTest {
    @Test
    fun `both sync methods agree before and after a build script edit with Isolated Projects enabled`() {
        val build = Build(isolated = true)

        val first = build.synced(build.runner)
        val second = build.synced(build.runner)
        build.root.file("lib/build.gradle.kts", "plugins {\n    `java-library`\n}\n")
        val third = build.synced(build.runner)
        val byTask = build.synced(GradleProcess)

        assertThat(first.keys).containsExactly("%.json", "%app.json", "%lib.json")
        assertThat(first.getValue("%.json")).contains("\"isolated\":true")
        assertThat(second).isEqualTo(first)
        assertThat(third).isEqualTo(byTask)
        assertThat(third.getValue("%lib.json")).isNotEqualTo(first.getValue("%lib.json"))
        assertThat(third.getValue("%app.json")).isEqualTo(first.getValue("%app.json"))
        assertThat(build.tasks).isEqualTo(1)
        assertThat(build.logged).isEmpty()
        assertThat(build.runner.routes().single()).endsWith("next by the Tooling API")
        assertThat(build.route.agentFailure()).isNull()
    }

    @Test
    fun `without Isolated Projects every sync runs the task and Gradle never receives the agent`() {
        val build = Build(isolated = false)

        val first = build.synced(build.runner)
        val second = build.synced(build.runner)

        assertThat(first.getValue("%.json")).contains("\"isolated\":false")
        assertThat(second).isEqualTo(first)
        assertThat(build.tasks).isEqualTo(2)
        assertThat(build.fetches).isEqualTo(0)
        assertThat(build.runner.routes().single()).endsWith("next by the task (Isolated Projects is not active in the build)")
    }

    @Test
    fun `cancels a timed out fetch and starts the next one from scratch`() {
        val build = Build(isolated = true)

        val ended =
            assertThrows<StoppedException> { build.models.fetch(build.root, build.arguments, build.output, Duration.ZERO, CompletableFuture()) }
        val dropped =
            assertThrows<StoppedException> {
                ToolingModels(agent, record, "512m", Duration.ofMinutes(1), Duration.ZERO)
                    .fetch(build.root, build.arguments, build.output, Duration.ZERO, CompletableFuture())
            }
        val fetched = build.models.fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture())

        assertThat(ended).hasMessageThat().isEqualTo("took longer than 0 s")
        assertThat(dropped).hasMessageThat().isEqualTo("took longer than 0 s")
        assertThat(fetched.keys).containsExactly("project :", "project :app", "project :lib")
    }

    @Test
    fun `an unwanted fetch finishes and reports that it stopped`() {
        val build = Build(isolated = true)
        build.synced(build.runner)

        val stopped = CompletableFuture.completedFuture(Unit)

        assertThat(build.runner.run(build.command, build.root, build.output, LIMIT, stopped)).isEqualTo(TIMED_OUT)
        assertThat(build.route.declined(build.root)).isNull()
        assertThat(build.tasks).isEqualTo(1)
    }

    @Test
    fun `a Gradle configuration error fails the fetch and falls back to the task`() {
        val build = Build(isolated = true)
        build.synced(build.runner)
        build.root.file("lib/build.gradle.kts", "error(\"this build is broken\")\n")

        assertThrows<GradleConnectionException> { build.models.fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture()) }
        val exit = build.runner.run(build.command, build.root, build.output, LIMIT, CompletableFuture())

        assertThat(exit).isNotEqualTo(0)
        assertThat(build.tasks).isEqualTo(2)
        assertThat(build.logged.single()).contains("this build is broken")
        assertThat(build.route.declined(build.root)).contains("so the task runs until the worker restarts")
    }
}
