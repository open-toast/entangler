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

import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.WholeJars
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Commands
import com.toasttab.entangler.cli.Compiled
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.cli.Status
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.engine.BaselineSlices
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.Relief
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.collected
import com.toasttab.entangler.engine.collectors
import com.toasttab.entangler.engine.heapAfterCollection
import com.toasttab.entangler.engine.metaspace
import com.toasttab.entangler.engine.unloaded
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.incremental.AUDIT_EVERY
import com.toasttab.entangler.incremental.Blocks
import com.toasttab.entangler.incremental.CANCEL_GRACE
import com.toasttab.entangler.incremental.IncrementalRunner
import com.toasttab.entangler.incremental.Route
import com.toasttab.entangler.incremental.Suspects
import com.toasttab.entangler.incremental.SyncAction
import com.toasttab.entangler.incremental.ToolingModels
import com.toasttab.entangler.incremental.actionKey
import com.toasttab.entangler.incremental.gradleUserHome
import com.toasttab.entangler.incremental.installAgent
import com.toasttab.entangler.incremental.seed
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Looking
import com.toasttab.entangler.workspace.MODELS_KEPT
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.SyncLog
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.git
import com.toasttab.entangler.workspace.gitDirectory
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readDeleted
import com.toasttab.entangler.workspace.readDiffering
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readSurvey
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.InstantSource
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.system.exitProcess
import com.github.benmanes.caffeine.cache.Scheduler as CacheScheduler

/** Serves the installation specified in [args] after `serve` and exits with the worker's exit status. For any other [args], exits with 2. */
fun main(args: Array<String>) {
    exitProcess(run(args.toList(), System.getenv()))
}

internal fun run(arguments: List<String>, environment: Map<String, String>): Int {
    val home = arguments.takeIf { it.size == 2 && it[0] == "serve" }?.let { homeOf(Path.of(it[1]).toAbsolutePath().normalize(), environment) }
    if (home == null) {
        System.err.println("usage: serve <installation>, started by bin/entangle, which names the port and the directories")
        return 2
    }
    val log = WorkerLog(home.logs.resolve("worker.log"), InstantSource.system())
    return Worker(home, environment, log, Timers(log::failure), ::monotonic) { Runtime.getRuntime().addShutdownHook(Thread(it)) }.serve()
}

internal class Worker(
    private val home: Home,
    environment: Map<String, String>,
    private val log: WorkerLog,
    private val deadlines: Deadlines,
    private val now: () -> Duration,
    private val atExit: (() -> Unit) -> Unit
) {
    private val watching = FileSystems.getDefault().newWatchService()
    private val watcher = DirectoryWatcher(watching, notified(watching), log::failure)
    private val spans = Spans()
    private val userHome = Path.of(System.getProperty("user.home"))
    private val worktrees = Worktrees(spans, watcher, userHome)
    private val settings = Settings(home, environment)
    private val toolchain = Toolchain(spans, FRESH)
    private val disk = Disk(spans, FRESH, UNUSED, now, InstantSource.system()::instant)
    private val baselines = BaselineSlices(home.scratch, disk)
    private val shadows = Shadows(home.scratch, disk, settings.sessionIdle, now)
    private val whole = WholeJars(disk, home.scratch.resolve("jars"), now)
    private val extensions = home.extensionJars.map { it.name }
    private val providers = ServiceLoader.load(AnalyzerProvider::class.java).toList()
    private val roster: Roster = Roster(providers.flatMap { it.sections }) { providers.flatMap { it.analyzers(host) } }
    init {
        installAgent(home.shippedAgent, home.agent)?.let(log::line)
    }

    private val route =
        Route(
            settings::route,
            settings.syncDaemonOwn,
            home.agent,
            home.cache.resolve("asked/facts"),
            gradleUserHome(environment),
            disk::identity,
            InstantSource.system()::instant
        )
    private val syncs = SyncLog(Journal(home.logs, "syncs"), InstantSource.system())
    private val wirings =
        Wirings(
            spans,
            home,
            disk,
            toolchain,
            { Thread.ofVirtual().name("wiring").start(it) },
            watcher,
            CacheScheduler.systemScheduler(),
            IncrementalRunner(
                GradleProcess,
                route,
                ToolingModels(
                    home.agent,
                    route.accepted,
                    actionKey(home.mode.parent),
                    settings.syncDaemonIdle,
                    CANCEL_GRACE,
                    settings.syncDaemonHeap,
                    ::SyncAction
                ),
                InstantSource.system()::instant,
                { series, took -> stats.record(series, took) },
                Blocks { seed(home.routeSeed, Random::nextLong) },
                { ManagementFactory.getOperatingSystemMXBean().systemLoadAverage },
                AUDIT_EVERY,
                Suspects(home.cache.resolve("asked")),
                log::line,
            ),
            InstantSource.system()::instant,
            settings.syncQuiet,
            roster,
            log::line,
            syncs::line,
        ) { root, arguments -> git(root, arguments) }
    private val models =
        ModuleModels(
            spans,
            FRESH,
            { Thread.ofVirtual().name("classpaths").start(it) },
            now,
            InstantSource.system(),
            wirings::preferred,
            wirings::of,
        )
            .also {
                wirings.tally = it::counted
                wirings.renew = it::synced
                wirings.wired = it::wired
            }
    private val host = AnalyzerHost(spans, home, settings, toolchain, wirings, models, baselines, shadows, whole, disk)
    private val analyzers = roster.analyzers
    private val cache = ResultCache(RESULTS_IN_MEMORY)
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system(), log::failure)
    private val trims: Trailing = Trailing(deadlines, settings.sessionIdle, TRIM_STEP, now, ::trim)
    private val scheduler =
        Scheduler(
            analyzers = analyzers,
            cache = cache,
            warmUpRuns = settings.warmUpRuns,
            stats = stats,
            history = SessionHistory(settings.sessionIdle, InstantSource.system()),
            holders = Holders(settings.agentLimit),
            now = now,
            deadlines = deadlines,
            runLimit = RUN_LIMIT,
            stalled = ::stalled,
            ended = {
                trims.note()
                relief.check()
            },
            onError = log::failure,
        )
    private val relief: Relief =
        Relief(
            ::metaspace,
            ::unloaded,
            { heapAfterCollection(collectors()) },
            ::collected,
            scheduler::kept,
            { scheduler.trim(Duration.ZERO) },
            host::spare,
            log::line,
        )
    private val idle: Quiet = Quiet(deadlines, settings.idleLimit, now, ::idled)
    private val events = Journal(home.logs, "events")
    private val sessions = Sessions(SESSION_KEPT, settings.agentIdle, now, InstantSource.system(), deadlines, scheduler::released)
    private val guidance =
        Guidance(
            spans,
            worktrees,
            wirings,
            scheduler,
            roster,
            sessions,
            events,
            settings,
            stats,
            home.launcher,
            HEARD_WITHIN,
            InstantSource.system(),
            FileClock(home.stamp),
            Looking(::readDiffering, ::readSurvey, ::readCommitted, ::readDeleted, ::readHead),
            now,
            deadlines,
            log::failure,
        )
    private val updates =
        Updates(BuildConfig.COMMIT, home.update, home.launcher, InstantSource.system()) {
            if (home.source && gitDirectory(home.root) != null) mainCommit(home.root) else null
        }
    private val check = Check(worktrees, wirings, scheduler, InstantSource.system()) { Thread.sleep(it) }
    private val fronts: Fronts = Fronts(HARNESSES, ::hook, ::command, check::timings, { idle.resume() }, log::failure)
    private val commands =
        Commands(
            home,
            userHome,
            settings,
            stats,
            events,
            worktrees,
            wirings,
            Status(home, settings, updates, sessions, fronts, scheduler, cache, worktrees, wirings, toolchain, extensions) { watcher.size },
            check,
            Format(worktrees, wirings, analyzers.sortedBy { it.cost }.map { it::format }),
            Compiled(worktrees, wirings, host, analyzers),
            HARNESSES,
        )
    private val ended = CompletableFuture<Int>()
    private var collected = Duration.ZERO
    private var measured = now()
    private var statsWritten = measured
    private var swept: Duration? = null

    /** Keep a strong reference to the lock while the worker runs. Otherwise garbage collection can close its channel and release the lock. */
    private var lock: FileLock? = null

    fun serve(): Int {
        home.run.createDirectories(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY)))
        listOf(home.logs, home.cache, home.scratch).forEach { it.createDirectories() }
        lock = FileChannel.open(home.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
        if (lock == null) {
            return 0
        }
        shadows.clear()
        baselines.clear()
        wirings.clear()
        atExit {
            home.socket.deleteIfExists()
            stats.close()
        }
        try {
            fronts.listenHttp(home.port)
        } catch (failure: IOException) {
            log.failure("http listener", failure)
            System.err.println("entangler: port ${home.port} is taken, perhaps by another installation's worker. $PORT_ADVICE")
            return 1
        }
        try {
            home.given.writeText(given(HARNESSES))
            fronts.listenUnix(home.socket, deadlines)
            log.line("ready pid=${ProcessHandle.current().pid()} port=${fronts.httpPort}")
            Thread.ofVirtual().name("updates").start(updates::refresh)
            Thread.ofVirtual().name("sweep").start(::tidy)
            idle.touch()
        } catch (failure: Throwable) {
            log.failure("startup", failure)
            System.err.println("entangler: the worker could not start: $failure")
            fronts.close()
            lock?.channel()?.close()
            return 1
        }
        return ended.join()
    }

    private fun command(words: List<String>): String {
        val reply = commands.run(words)
        reply.exit?.let { status -> deadlines.after(STOP_DELAY) { ended.complete(status) } }
        return reply.text
    }

    private fun stalled(run: String) {
        log.line("$run has run for more than ${RUN_LIMIT.toMinutes()} minutes, so this worker ends and the next event starts another")
        ended.complete(1)
    }

    private fun idled() {
        if (fronts.mcpConnections.get() == 0) {
            log.line("idle exit")
            ended.complete(0)
        }
    }

    private fun trim() {
        scheduler.trim(settings.sessionIdle)
        tidy()
    }

    @Synchronized
    private fun tidy() {
        val time = now()
        if (swept?.let { time - it < SWEEP_EVERY } == true) {
            return
        }
        swept = time
        sweep(home.scratch, SCRATCH_OWNED, SCRATCH_KEPT, InstantSource.system()).forEach { log.line("deleted $it, unused for a day") }
        whole.trim(SCRATCH_KEPT).forEach { log.line("deleted $it, a jar copy that no analysis by this worker asked for in the last day") }
        sweepModels(home.sync, MODELS_KEPT, InstantSource.system()).forEach {
            log.line("deleted $it, whose checkout is gone or unused for 14 days")
        }
    }

    @Synchronized
    private fun measure() {
        val time = now()
        val since = time - measured
        if (since < MEASURE_EVERY) {
            return
        }
        val collecting = Duration.ofMillis(ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime })
        val runtime = Runtime.getRuntime()
        stats.record("heap used MB", (runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE)
        if (since < MEASURE_EVERY.multipliedBy(2)) {
            stats.record("collecting µs per half minute", collecting - collected)
        }
        collected = collecting
        measured = time
        if (time - statsWritten >= STATS_EVERY) {
            statsWritten = time
            Thread.ofVirtual().name("stats").start(stats::flush)
        }
    }

    private fun hook(event: Event): Answer {
        val started = now()
        idle.touch()
        trims.note()
        try {
            val answer = guidance.handle(event)
            val opening = event.moment in SESSION_OPENERS
            if (opening) {
                Thread.ofVirtual().name("updates").start(updates::refresh)
            }
            val difference = if (opening && settings.mode() != Mode.OFF) updates.tell(event.session) else null
            return if (difference == null) answer else answer.copy(notice = difference)
        } finally {
            measure()
            stats.record("hook µs|${event.harness.name}|${event.moment.label}", now() - started)
            stats.record("sessions active within a minute", sessions.active(ACTIVE).toLong())
        }
    }
}

private const val RESULTS_IN_MEMORY = 4_000
private const val PORT_ADVICE = "Stop that, or name another port in ENTANGLER_PORT."
private const val OWNER_ONLY = "rwx------"

internal val SCRATCH_OWNED = setOf("shadow", "baseline", "empty", "jars", "sync")
private val SCRATCH_KEPT = Duration.ofDays(1)
private val SWEEP_EVERY = Duration.ofHours(1)
internal const val MEGABYTE = 1024 * 1024
private val MEASURE_EVERY = Duration.ofSeconds(30)
private val TRIM_STEP = Duration.ofSeconds(30)
private val STOP_DELAY = Duration.ofMillis(100)

private val RUN_LIMIT = Duration.ofMinutes(5)
private val STATS_EVERY = Duration.ofMinutes(10)
private val ACTIVE = Duration.ofMinutes(1)
private val SESSION_KEPT = Duration.ofHours(12)

// Keep this below five seconds, the shortest timeout a harness gives a hook.
private val HEARD_WITHIN = Duration.ofSeconds(4)
private val SESSION_OPENERS = setOf(Moment.SESSION_START, Moment.PROMPT)

private val HARNESSES = ServiceLoader.load(Harness::class.java).toList()

internal fun given(harnesses: List<Harness>): String =
    harnesses.flatMap { harness -> harness.setup.given.map { "$it ${harness.name}\n" } }.joinToString("")
