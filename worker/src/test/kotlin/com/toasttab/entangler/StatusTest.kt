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
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.cli.Status
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class StatusTest(
    @TempDir temporary: Path
) {
    private val synced = SyncedRepository(temporary)
    private val home = synced.home
    private val settings = Settings(home, mapOf("ENTANGLER_AGENT_SESSIONS" to "2"))
    private val keeping = Keeping()
    private val cache = ResultCache(100)
    private var now = Duration.ZERO
    private val scheduler =
        Scheduler(
            analyzers = listOf(keeping),
            cache = cache,
            warmUpRuns = 0,
            stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, _ -> },
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(settings.agentLimit),
            now = { now },
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, failure -> throw failure },
        )
    private val sessions = Sessions(Duration.ofHours(12), settings.agentIdle, { now }, InstantSource.system(), Never, scheduler::released)
    private val fronts = Fronts(emptyList(), { Answer() }, { "" }, { _, _ -> "" }, {}) { _, failure -> throw failure }
    private val extensions = mutableListOf<String>()
    private val worktrees = Worktrees(SPANS, Unwatched, USER_HOME)
    private val wirings = synced.wirings()
    private val status = status(settings, wirings)

    private fun status(settings: Settings, wirings: Wirings): Status =
        Status(
            home,
            settings,
            Updates(null, home.update, home.launcher, InstantSource.system()) { null },
            sessions,
            fronts,
            scheduler,
            cache,
            worktrees,
            wirings,
            Toolchain(SPANS, Duration.ZERO),
            extensions,
        ) { 7 }

    private fun works(id: String, module: String) {
        sessions.get(id)
        scheduler.submit(Target(synced.worktree, "$module/$id.kt", "class A"), holder = id).getValue("keeping").join()
        scheduler.settle()
    }

    @Test
    fun `status lists the worker's startup extension jars and omits the list when there are none`() {
        assertThat(status.render().lines().filter { it.startsWith("extensions") }).isEmpty()

        extensions += listOf("one.jar", "two.jar")

        assertThat(status.render().lines()).contains("extensions one.jar, two.jar")
    }

    @Test
    fun `status shows log paths, what is in memory, how many sessions use it and what was released`() {
        works("one", "app")
        works("two", "lib")
        now += Duration.ofMinutes(21)
        works("three", "app")
        sessions.rest()

        val said = status.render().lines()

        assertThat(said).contains("logs ${home.logs}, cache ${home.cache}, runtime ${home.run}")
        assertThat(said).contains("sessions 3, MCP connections 0, analyzers [keeping], 0 jobs under way")
        assertThat(said).contains("7 directories watched for changes")
        assertThat(said).contains("kept: keeping 1 sessions, held by 1 of at most 2 agent sessions, 3 results in memory (0 evicted)")
        assertThat(said).contains(
            "released: 2 sessions resting, 2 rests after 20 idle minutes closed 1 compiler sessions, 1 sessions gave theirs up to the limit"
        )
    }

    @Test
    fun `status shows whether the Tooling API is enabled and each synced build's last and next sync method`() {
        val routed =
            object : SyncRunner {
                override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int =
                    0

                override fun routes(): List<String> =
                    listOf("the agent: add -javaagent:/kept/agent.jar", "sync of /a/build: last synced by the task at noon")

                override fun last(build: Path): String =
                    "the Tooling API"
            }
        val on = Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to "on"))
        val logged = mutableListOf<String>()
        val wirings = synced.wirings(routed, Instant::now, logged::add)

        val said = status(on, wirings).render().lines()
        val synced = wirings.sync(synced.worktree)

        assertThat(synced.trim()).endsWith(" s, by the Tooling API")
        assertThat(logged.last()).endsWith(" s, by the Tooling API")

        assertThat(status.render().lines()).contains("sync through the Tooling API off, from the default")
        assertThat(status.render().lines().filter { it.startsWith("  sync of") }).isEmpty()
        assertThat(said).contains("sync through the Tooling API on, from ENTANGLER_INCREMENTAL_SYNC")
        assertThat(
            said
        ).containsAtLeast("  the agent: add -javaagent:/kept/agent.jar", "  sync of /a/build: last synced by the task at noon").inOrder()
    }

    @Test
    fun `status warns when the build and worker use different Java versions`() {
        worktrees.at(synced.main)
        val before = status.render().lines()
        synced.main.resolve("gradle/gradle-daemon-jvm.properties").writeText("#generated\ntoolchainVendor=any\ntoolchainVersion=8\n")

        val said = status.render().lines()

        assertThat(before).contains("repository ${synced.main}, 1 worktrees searched for build outputs")
        assertThat(before.filter { "WARNING" in it }).isEmpty()
        assertThat(said.single { "WARNING" in it })
            .startsWith("  WARNING: this repository builds on Java 8 and the worker runs on ${Runtime.version().feature()};")
    }

    @Test
    fun `status shows total and missing jar counts for each tool the build resolved`() {
        val kept = synced.base.resolve("jars/detekt-cli.jar").also { it.parent.createDirectories() }.also { it.writeText("") }
        val gone = synced.base.resolve("jars/detekt-core.jar")
        val root = """{"path": ":", "dir": "", "sections": {"detekt": {"version": "2.0.0", "classpath": ["$kept", "$gone"], "tasks": []}}}"""
        synced.report(synced.main, root, """{"path": ":app", "dir": "app"}""", emptyMap())
        wirings.sync(synced.worktree)
        worktrees.at(synced.main)

        val missing = status.render().lines()
        gone.writeText("")
        val whole = status.render().lines()

        assertThat(missing).contains("  tool detekt 2.0.0: 1 of 2 jars are gone")
        assertThat(whole).contains("  tool detekt 2.0.0: 2 jars")
    }

    @Test
    fun `status reports where and when each analyzer artifact was built or that no worktree built it`() {
        val checks = "rules/build/libs/checks.jar"
        val app = """{"path": ":app", "dir": "app", "compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1", "checks": ["$checks"]}}}"""
        synced.report(synced.main, """{"path": ":", "dir": ""}""", app, emptyMap())
        wirings.sync(synced.worktree)
        worktrees.at(synced.main)

        val unbuilt = status.render().lines()
        val jar = synced.main.resolve(checks).also { it.parent.createDirectories() }.also { it.writeText("") }
        val built = status.render().lines()

        assertThat(unbuilt).contains("  built $checks: not built in any worktree")
        assertThat(built.single { it.startsWith("  built $checks: ") }).startsWith("  built $checks: $jar (")
    }
}
