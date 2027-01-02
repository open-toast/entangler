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

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.WholeJars
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.engine.BaselineSlices
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import com.github.benmanes.caffeine.cache.Scheduler as CacheScheduler

internal fun hostOver(
    home: Home,
    worktree: Worktree,
    runner: SyncRunner = GradleProcess,
    clock: () -> Instant = Instant::now,
    fresh: Duration = Duration.ZERO,
    classpaths: Duration = fresh,
    refresher: Executor = Executor(Runnable::run),
    git: (Path, List<String>) -> String? = ::gitOutput,
    syncing: () -> Instant = Instant::now,
    made: (Wirings) -> Unit = {},
): AnalyzerHost {
    home.tools.createDirectories()
    System.getProperty("entangler.tools").split(File.pathSeparator).map(Path::of).forEach {
        Files.createSymbolicLink(home.tools.resolve(it.name), it)
    }
    val disk = Disk(SPANS, fresh, UNUSED, ::monotonic, clock)
    val toolchain = Toolchain(SPANS, fresh)
    val wirings =
        Wirings(
            SPANS,
            home,
            disk,
            toolchain,
            Runnable::run,
            Unwatched,
            CacheScheduler.disabledScheduler(),
            runner,
            syncing,
            Duration.ZERO,
            builtIn,
            {},
            {},
            git,
        )
    settleAfterEach(wirings, runner)
    made(wirings)
    wirings.sync(worktree)
    val models = ModuleModels(SPANS, classpaths, refresher, ::monotonic, InstantSource { clock() }, wirings::preferred, wirings::of)
    wirings.renew = models::synced
    wirings.wired = models::wired
    return AnalyzerHost(
        SPANS,
        home,
        Settings(home, emptyMap()),
        toolchain,
        wirings,
        models,
        BaselineSlices(home.scratch, disk),
        Shadows(home.scratch, disk, Duration.ofMinutes(30), ::monotonic),
        WholeJars(disk, home.scratch.resolve("jars"), ::monotonic),
        disk
    )
}

internal fun hostOf(directory: Path, worktree: Worktree): AnalyzerHost {
    val home = homeAt(directory.createDirectories().toRealPath().resolve("tool"))
    listOf(home.logs, home.scratch).forEach { it.createDirectories() }
    return hostOver(home, worktree)
}

internal class SyncedEngine(
    directory: Path,
    rootProject: String,
    app: String,
    states: Map<String, String> = emptyMap(),
    runner: SyncRunner = GradleProcess,
) {
    val synced = SyncedRepository(directory)
    val host: AnalyzerHost

    lateinit var wirings: Wirings
        private set

    var ahead: Duration = Duration.ZERO

    init {
        synced.report(synced.main, rootProject, app, states)
        host = hostOver(synced.home, synced.worktree, runner, clock = { Instant.now() + ahead }) { wirings = it }
    }

    fun target(relPath: String, content: String): Target =
        Target(synced.worktree, relPath, content)
}

internal class SyncedOnce : SyncRunner {
    private val synced = AtomicBoolean()

    @Volatile
    var held = false
        private set

    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        if (synced.compareAndSet(false, true)) {
            return GradleProcess.run(command, directory, output, limit, stop)
        }
        held = true
        stop.join()
        held = false
        return TIMED_OUT
    }
}

internal fun unlisted(directory: Path, files: List<String>, made: (Host) -> Analyzer): List<String> {
    val synced = SyncedRepository(directory)
    val analyzer = made(hostOver(synced.home, synced.worktree, git = { _, _ -> null }))
    return files.map { file ->
        val plan = analyzer.plan(Target(synced.worktree, file, ""))
        (plan as? Plan.Skip)?.let { "${it.code}: ${it.reason}" } ?: plan.toString()
    }
}

internal const val UNLISTED = "git: git gave no answer about which Gradle builds the checkout has: check again"
