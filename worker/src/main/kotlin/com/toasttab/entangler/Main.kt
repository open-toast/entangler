package com.toasttab.entangler

import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Commands
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.cli.Status
import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.BufAnalyzer
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.LintAnalyzer
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.SpotlessAnalyzer
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.ServiceLoader
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "serve") {
        Worker(Home(Path.of(args[1]).toAbsolutePath().normalize())).serve()
    } else {
        System.err.println("usage: serve <home directory>")
        exitProcess(2)
    }
}

internal class Worker(
    private val home: Home
) {
    private val log = WorkerLog(home.logs.resolve("worker.log"))
    private val worktrees = Worktrees()
    private val settings = Settings(home, System.getenv())
    private val toolchain = Toolchain(home, FRESH, log::line)
    private val disk = Disk(FRESH, UNUSED, ::monotonic)
    private val baselines = Baselines(home.scratch, disk)
    private val shadows = Shadows(home.scratch, disk, settings.sessionIdle, ::monotonic)
    private val wirings = Wirings(home, disk, toolchain, { Thread.ofVirtual().name("wiring").start(it) }, log::line)
    private val models = ModuleModels(FRESH, MODULE_LAYOUT, { Thread.ofVirtual().name("classpaths").start(it) }, wirings::preferred, wirings::of)
    private val host = Host(home, settings, toolchain, wirings, models, baselines, shadows, disk)
    private val detektLoaders = Loaders(DetektProtocol::class.java, "com.toasttab.entangler.bridge.detekt.DetektBridge")
    private val cache = ResultCache(RESULTS_IN_MEMORY)
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system(), log::failure)
    private val spotless = SpotlessAnalyzer(host)
    private val buf = BufAnalyzer(host)
    private val scheduler =
        Scheduler(
            analyzers =
            listOf(
                LintAnalyzer(host),
                DetektAnalyzer(true, host, detektLoaders),
                DetektAnalyzer(false, host, detektLoaders),
                buf,
                spotless,
            ),
            cache = cache,
            warmUpRuns = settings.warmUpRuns,
            stats = stats,
            history = SessionHistory(settings.sessionIdle, InstantSource.system()),
            now = ::monotonic,
            onError = log::failure,
        )
    private val events = Journal(home.logs, "events")
    private val sessions = Sessions(SESSION_KEPT, ::monotonic)
    private val guidance = Guidance(worktrees, wirings, scheduler, sessions, events, settings, stats, home.launcher, HEARD_WITHIN)
    private val updates =
        Updates(home.commit.takeIf { it.exists() }?.readText(), home.update, home.launcher, InstantSource.system()) { mainCommit(home.root) }
    private val check = Check(worktrees, wirings, scheduler)
    private val fronts: Fronts = Fronts(HARNESSES, ::hook, { commands.run(it) }, check::timings, log::failure)
    private val commands =
        Commands(
            home,
            settings,
            stats,
            events,
            worktrees,
            wirings,
            Status(settings, updates, sessions, fronts, scheduler, cache, worktrees, wirings, toolchain),
            check,
            Format(worktrees, wirings, listOf(spotless::format, buf::format)),
            HARNESSES,
        )
    private var collected = Duration.ZERO
    private var statsWritten = Instant.now()

    /** Keep a strong reference to the lock while the worker runs. Otherwise garbage collection can close its channel and release the lock. */
    private var lock: FileLock? = null

    fun serve() {
        listOf(home.run, home.logs, home.cache, home.scratch).forEach { it.createDirectories() }
        lock = FileChannel.open(home.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
        if (lock == null) {
            exitProcess(0)
        }
        System.setProperty("kotlin.environment.keepalive", "true")
        System.setProperty("android.lint.skip.bytecode.verifier", "true")
        shadows.clear()
        baselines.clear()
        Runtime.getRuntime().addShutdownHook(
            Thread {
                home.socket.deleteIfExists()
                stats.close()
            }
        )
        try {
            fronts.listenHttp(home.httpPort())
        } catch (failure: IOException) {
            log.failure("http listener", failure)
            System.err.println("entangler: port ${home.httpPort()} is taken, perhaps by another installation's worker. $PORT_ADVICE")
            exitProcess(1)
        }
        fronts.listenUnix(home.socket)
        log.line("ready pid=${ProcessHandle.current().pid()} port=${fronts.httpPort}")
        while (true) {
            Thread.ofVirtual().name("updates").start(updates::refresh)
            Thread.sleep(HOUSEKEEPING)
            scheduler.stalled(RUN_LIMIT)?.let {
                log.line("$it has run for more than ${RUN_LIMIT.toMinutes()} minutes, so this worker ends and the next event starts another")
                exitProcess(1)
            }
            if (fronts.mcpConnections.get() == 0 && Duration.between(guidance.lastEvent, Instant.now()) > settings.idleLimit) {
                log.line("idle exit")
                exitProcess(0)
            }
            scheduler.trim(settings.sessionIdle)
            measure()
        }
    }

    private fun measure() {
        val collecting = Duration.ofMillis(ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime })
        val time = Instant.now()
        if (Duration.between(guidance.lastEvent, time) < HOUSEKEEPING) {
            val runtime = Runtime.getRuntime()
            stats.record("heap used MB", (runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE)
            stats.record("collecting µs per half minute", collecting - collected)
        }
        collected = collecting
        if (Duration.between(statsWritten, time) >= STATS_EVERY) {
            statsWritten = time
            stats.flush()
        }
    }

    private fun hook(event: Event): Answer {
        val started = monotonic()
        try {
            val answer = guidance.handle(event)
            val difference = if (event.moment in SESSION_OPENERS && settings.mode() != Mode.OFF) updates.tell(event.session) else null
            return if (difference == null) answer else answer.copy(notice = difference)
        } finally {
            stats.record("hook µs|${event.harness.name}|${event.moment.label}", monotonic() - started)
            stats.record("sessions active within a minute", sessions.active(ACTIVE).toLong())
        }
    }
}

private const val RESULTS_IN_MEMORY = 4_000
private const val PORT_ADVICE = "Stop that, or name another port in var/port."
internal const val MEGABYTE = 1024 * 1024
private val HOUSEKEEPING = Duration.ofSeconds(30)

private val RUN_LIMIT = Duration.ofMinutes(5)
private val STATS_EVERY = Duration.ofMinutes(10)
private val ACTIVE = Duration.ofMinutes(1)
private val SESSION_KEPT = Duration.ofHours(12)

// Keep this below five seconds, the shortest timeout a harness gives a hook.
private val HEARD_WITHIN = Duration.ofSeconds(4)
private val MODULE_LAYOUT = Duration.ofMinutes(10)
private val SESSION_OPENERS = setOf(Moment.SESSION_START, Moment.PROMPT)

private val HARNESSES = ServiceLoader.load(Harness::class.java).toList()
