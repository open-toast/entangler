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
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.syncArguments
import org.gradle.tooling.BuildAction
import org.gradle.tooling.GradleConnectionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk

private val LIMIT = Duration.ofMinutes(10)
private val GRACE = Duration.ofMinutes(1)

private val HELD_WITHIN = Duration.ofMinutes(2)
private val KEY = actionKey(Path.of("/the/settings/of/a/worker"))
private const val HEAP = "300m"
private const val REUSED = "Configuration cache entry reused."

private fun reloaded(agents: ArrayList<String>, key: String): BuildAction<HashMap<String, String>> {
    val loader =
        object : URLClassLoader(arrayOf(SyncAction::class.java.protectionDomain.codeSource.location), SyncAction::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name.startsWith(
                        "com.toasttab.entangler.incremental."
                    )
                ) {
                    findLoadedClass(name) ?: findClass(name)
                } else {
                    super.loadClass(name, resolve)
                }
        }
    val made =
        loader.loadClass(
            SyncAction::class.java.name
        ).getDeclaredConstructor(ArrayList::class.java, String::class.java).newInstance(agents, key)
    @Suppress("UNCHECKED_CAST")
    return made as BuildAction<HashMap<String, String>>
}

private val repository: Path = Path.of(System.getProperty("entangler.launcher")).parent.parent

private val agent: Path = Path.of(System.getProperty("entangler.agent"))

private class Build(
    directory: Path,
    isolated: Boolean,
    private val marked: Boolean = true,
    dedicated: Boolean = false,
) {
    val root: Path = directory.resolve("incremental").createDirectories().toRealPath()
    val out: Path = root.resolveSibling("${root.fileName}-out")
    val output: Path = root.resolveSibling("${root.fileName}-printed")
    val logged = mutableListOf<String>()
    var tasks = 0

    var marker: String? = null
    val fetches = mutableListOf<Boolean>()
    private val counted =
        SyncRunner { command, directory, output, limit, stop ->
            tasks++
            GradleProcess.run(command, directory, output, limit, stop)
        }
    val route =
        Route(
            { SyncRoute.ON },
            dedicated,
            agent,
            root.resolveSibling("${root.fileName}-facts"),
            root.resolveSibling("no-user-home"),
            { files -> files.joinToString("|") { if (it.exists()) it.readText() else "" } },
            Instant::now,
        )
    private val daemon = ToolingModels(agent, route.accepted, KEY, Duration.ofMinutes(1), GRACE, HEAP, ::SyncAction)
    val models =
        ModelSource { build, arguments, output, limit, stop, own ->
            fetches += own
            daemon.fetch(build, arguments, output, limit, stop, own)
        }
    val runner =
        IncrementalRunner(counted, route, models, Instant::now, { _, _ ->
        }, Blocks { 0 }, { 0.0 }, AUDIT_EVERY, Suspects(root.resolveSibling("asked")), logged::add)

    init {
        listOf("gradlew", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties").forEach {
            Files.copy(repository.resolve(it), root.resolve(it).also { copy -> copy.parent.createDirectories() })
        }
        root.resolve("gradlew").toFile().setExecutable(true)
        root.file("settings.gradle.kts", "rootProject.name = \"fixture\"\ninclude(\"app\", \"lib\")\n")
        root.file("gradle.properties", "org.gradle.unsafe.isolated-projects=$isolated\norg.gradle.daemon.idletimeout=60000\n")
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
            listOf(
                "--no-scan",
                "--no-build-cache",
                "--console=plain",
                "-q",
                "--offline",
                "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=384m${if (marked) " \"-javaagent:$agent\"" else ""}",
            )

    @OptIn(ExperimentalPathApi::class)
    fun synced(runner: SyncRunner, stop: CompletableFuture<Unit> = CompletableFuture()): Map<String, String> {
        out.deleteRecursively()
        out.createDirectories()
        val exit = runner.run(command, root, output, LIMIT, stop)
        check(exit == 0) { "exit $exit: ${output.takeIf { it.exists() }?.readText()} $logged" }
        marker = out.resolve(DAEMON_AGENT).takeIf { it.exists() }?.readText()
        return out.walk().filter { it.name.endsWith(".json") }.associate { it.relativeTo(out).toString() to it.readText() }
    }

    val arguments: List<String> = Asked.of(command)!!.arguments
}

class ToolingModelsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `both routes agree before and after a build script edit when the build's daemons have the agent`() {
        val build = Build(temporary, isolated = true)

        val first = build.synced(build.runner)
        val marked = build.marker
        val second = build.synced(build.runner)
        build.root.file("lib/build.gradle.kts", "plugins {\n    `java-library`\n    `java-test-fixtures`\n}\n")
        val third = build.synced(build.runner)
        val byTask = build.synced(GradleProcess)

        assertThat(third.getValue("%lib.json")).contains("\"fixtures\":[[\"lib/build/libs/lib-test-fixtures.jar\"]]")
        assertThat(third.getValue("%lib.json")).contains("\"friends\":{")
        assertThat(third.getValue("%lib.json")).contains("\"sources\":{")
        assertThat(byTask.getValue("%lib.json")).contains("\"sources\":{")
        assertThat(first.getValue("%lib.json")).contains("\"fixtures\":[]")

        assertThat(marked).isEqualTo(build.route.revision)
        assertThat(build.marker).isEqualTo(build.route.revision)

        assertThat(first.keys).containsExactly("%.json", "%app.json", "%lib.json")
        assertThat(first.getValue("%.json")).contains("\"isolated\":true}")
        assertThat(second).isEqualTo(first)
        assertThat(third).isEqualTo(byTask)
        assertThat(third.getValue("%lib.json")).isNotEqualTo(first.getValue("%lib.json"))
        assertThat(third.getValue("%app.json")).isEqualTo(first.getValue("%app.json"))
        val behind = build.logged.count { "is thrown away, so the task runs this once" in it }
        assertThat(build.logged.count { "is asked of the Tooling API, on the build's Gradle daemons" in it }).isEqualTo(2)
        assertThat(build.logged).hasSize(4)
        assertThat(build.logged[1]).contains("having read 3 of 3 projects again and returned 0 from its cache")
        assertThat(build.logged[1]).contains("Configuration cache entry stored.")
        if (behind == 0) {
            assertThat(build.runner.last(build.root)).isEqualTo("the Tooling API, 1 of 3 projects read again")
        }
        assertThat(build.tasks).isEqualTo(1 + behind)
        assertThat(build.fetches).containsExactly(false, false)
        assertThat(build.runner.routes().last()).endsWith("next by the Tooling API on the build's Gradle daemons")
    }

    @Test
    fun `both routes agree at each sync as two projects add source directories one at a time`() {
        val build = Build(temporary, isolated = true)
        build.root.resolve("app/src/main").createDirectories()
        build.root.resolve("lib/src/main").createDirectories()
        build.synced(build.runner)
        build.synced(build.runner)

        build.root.resolve("app/src/testFixtures").createDirectories()
        val first = build.synced(build.runner)
        build.root.resolve("lib/src/testFixtures").createDirectories()
        val second = build.synced(build.runner)
        val third = build.synced(build.runner)
        val byTask = build.synced(GradleProcess)

        assertThat(first.getValue("%app.json")).contains("\"sets\":[\"main\",\"testFixtures\"]")
        assertThat(first.getValue("%lib.json")).contains("\"sets\":[\"main\"]")
        assertThat(second.getValue("%app.json")).contains("\"sets\":[\"main\",\"testFixtures\"]")
        assertThat(second.getValue("%lib.json")).contains("\"sets\":[\"main\",\"testFixtures\"]")
        assertThat(third).isEqualTo(second)
        assertThat(third).isEqualTo(byTask)
        assertThat(build.tasks).isEqualTo(1)
    }

    @Test
    fun `runs the task once after an ineffective sync, then has Gradle reread every project`() {
        val build = Build(temporary, isolated = true)
        build.synced(build.runner)
        build.synced(build.runner)
        build.synced(build.runner)
        val reused = build.logged.last { "answered in" in it }

        build.runner.unsatisfied(build.root)
        build.synced(build.runner)
        val byTask = build.tasks
        build.synced(build.runner)
        val afresh = build.logged.last { "answered in" in it }
        build.synced(build.runner)

        assertThat(reused).contains("having read 0 of 3 projects again")
        assertThat(byTask).isEqualTo(2)
        assertThat(afresh).contains("having read 3 of 3 projects again")
        assertThat(build.logged.last { "answered in" in it }).contains("having read 0 of 3 projects again")
        assertThat(build.tasks).isEqualTo(2)
    }

    @Test
    fun `starts a daemon with the agent if the build's daemons lack it`() {
        val build = Build(temporary, isolated = true, marked = false)

        build.synced(build.runner)
        val marked = build.marker
        build.root.file("lib/build.gradle.kts", "plugins {\n    `java-library`\n}\n")
        val second = build.synced(build.runner)
        val byTask = build.synced(GradleProcess)

        assertThat(marked).isEmpty()
        assertThat(second).isEqualTo(byTask)
        val behind = build.logged.count { "is thrown away, so the task runs this once" in it }
        assertThat(build.tasks).isEqualTo(1 + behind)
        assertThat(build.fetches).containsExactly(true)
        assertThat(build.logged.first()).isEqualTo("sync of ${build.root} is asked of the Tooling API, on a Gradle daemon of its own")
        assertThat(build.logged).hasSize(2)
        assertThat(build.runner.routes().last()).contains("next by the Tooling API on its own Gradle daemon, beside the build's")
    }

    @Test
    fun `reports a missing agent before requesting any models`() {
        val build = Build(temporary, isolated = true, marked = false)

        val failure =
            assertThrows<GradleConnectionException> {
                build.models.fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture(), false)
            }

        assertThat(generateSequence<Throwable>(failure) { it.cause }.map { it.message }.toList()).contains(UNMARKED + "null")
    }

    @Test
    fun `without Isolated Projects every sync runs the task and Gradle never receives the agent`() {
        val build = Build(temporary, isolated = false, marked = false)

        val first = build.synced(build.runner)
        val second = build.synced(build.runner)

        assertThat(first.getValue("%.json")).contains("\"isolated\":false")
        assertThat(second).isEqualTo(first)
        assertThat(build.tasks).isEqualTo(2)
        assertThat(build.fetches).isEmpty()
        assertThat(build.runner.routes().last()).endsWith("next by the task (Isolated Projects is not active in the build)")
    }

    @Test
    fun `uses the checkout daemon even if the build's own daemons have the agent`() {
        val build = Build(temporary, isolated = true, dedicated = true)
        build.synced(build.runner)
        val own = build.out.resolve(DAEMON_FILE).readText().substringBefore(' ')

        val kept = build.synced(build.runner)
        val again = build.synced(build.runner)
        val byTask = build.synced(GradleProcess)
        val answered = build.logged.filter { ": Gradle daemon " in it }.map { it.substringAfter(": Gradle daemon ").substringBefore(',') }

        assertThat(build.fetches).containsExactly(true, true)
        assertThat(kept).isEqualTo(byTask)
        assertThat(again).isEqualTo(byTask)
        assertThat(answered).hasSize(2)
        assertThat(answered.toSet()).hasSize(1)
        assertThat(answered).doesNotContain(own)
        assertThat(ProcessHandle.of(answered.first().toLong()).get().info().arguments().get().toList()).containsAtLeast("-Xms256m", "-Xmx$HEAP")
        assertThat(build.logged.last()).contains("having read 0 of 3 projects again")
        assertThat(build.runner.routes().last()).endsWith("next by the Tooling API on a Gradle daemon kept for this checkout's syncs")
    }

    @Test
    fun `a restarted worker reuses Gradle's cache while a client without the stable key starts fresh`() {
        val build = Build(temporary, isolated = true)
        val restarted = { key: String -> ToolingModels(agent, build.route.accepted, key, Duration.ofMinutes(1), GRACE, null, ::reloaded) }
        val printed = { key: String ->
            restarted(key).fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture(), false)
            build.output.readText()
        }
        build.synced(build.runner)
        val marked = build.marker
        val first = build.synced(build.runner)

        val again = restarted(KEY).fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture(), false)
        val found = build.output.readText()
        val plain = printed("a key without the token")
        val plainAgain = printed("a key without the token")

        assertThat(marked).isEqualTo(build.route.revision)
        assertThat(found).contains(REUSED)
        assertThat(
            again.filterKeys {
                it.startsWith(PROJECT)
            }.values
        ).containsExactlyElementsIn(first.filterKeys { !it.startsWith("shared/") }.values)
        assertThat(plain).doesNotContain(REUSED)
        assertThat(plainAgain).doesNotContain(REUSED)
    }

    @Test
    fun `cancels a timed out fetch and starts the next one from scratch`() {
        val build = Build(temporary, isolated = true)

        val ended =
            assertThrows<StoppedException> {
                build.models.fetch(build.root, build.arguments, build.output, Duration.ZERO, CompletableFuture(), false)
            }
        val dropped =
            assertThrows<StoppedException> {
                ToolingModels(agent, build.route.accepted, KEY, Duration.ofMinutes(1), Duration.ZERO, null, ::SyncAction)
                    .fetch(build.root, build.arguments, build.output, Duration.ZERO, CompletableFuture(), false)
            }
        val fetched = build.models.fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture(), false)

        assertThat(ended).hasMessageThat().isEqualTo("took longer than 0 s")
        assertThat(dropped).hasMessageThat().isEqualTo("took longer than 0 s")
        assertThat(
            fetched.keys
        ).containsExactly("project :", "project :app", "project :lib", "built :", "built :app", "built :lib", "daemon", "daemon started")
        assertThat(fetched.getValue("daemon").toLong()).isNotEqualTo(ProcessHandle.current().pid())
    }

    @Test
    @Timeout(600)
    fun `cancelling a fetch during Gradle configuration ends the fetch even if the build keeps running`() {
        val build = Build(temporary, isolated = true)
        val settings = build.root.resolve("settings.gradle.kts")
        val plain = settings.readText()
        val stop = CompletableFuture<Unit>()
        val ended =
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { held ->
                held.soTimeout = HELD_WITHIN.toMillis().toInt()
                settings.toFile().writeText("java.net.Socket(\"127.0.0.1\", ${held.localPort}).getInputStream().read()\n$plain")
                val fetching =
                    CompletableFuture.supplyAsync {
                        runCatching { build.models.fetch(build.root, build.arguments, build.output, LIMIT, stop, false) }
                    }
                held.accept().use {
                    stop.complete(Unit)
                    fetching.get(HELD_WITHIN.toMillis(), TimeUnit.MILLISECONDS).exceptionOrNull()
                }
            }
        settings.toFile().writeText(plain)
        val fetched = build.models.fetch(build.root, build.arguments, build.output, LIMIT, CompletableFuture(), false)

        assertThat(ended).isInstanceOf(StoppedException::class.java)
        assertThat(ended).hasMessageThat().isEqualTo("stopped")
        assertThat(fetched.keys).containsAtLeast("project :", "project :app", "project :lib")
    }

    @Test
    fun `cancels a fetch no longer needed at startup and reports it as stopped`() {
        val build = Build(temporary, isolated = true)
        build.synced(build.runner)

        val stopped = CompletableFuture.completedFuture(Unit)

        assertThat(build.runner.run(build.command, build.root, build.output, LIMIT, stopped)).isEqualTo(TIMED_OUT)
        assertThat(build.route.declined(build.root)).isNull()
        assertThat(build.tasks).isEqualTo(1)
    }

    @Test
    fun `a Gradle configuration failure breaks both sync methods and forces task retries until one succeeds`() {
        val build = Build(temporary, isolated = true)
        build.synced(build.runner)
        build.root.file("lib/build.gradle.kts", "error(\"this build is broken\")\n")

        val exit = build.runner.run(build.command, build.root, build.output, LIMIT, CompletableFuture())

        assertThat(exit).isNotEqualTo(0)
        assertThat(build.tasks).isEqualTo(2)
        assertThat(build.logged.single { ", so the task runs: " in it }).contains("this build is broken")
        assertThat(
            build.route.declined(build.root)
        ).endsWith("and the task sync after it failed as well, so the task runs until one goes through")
    }
}
