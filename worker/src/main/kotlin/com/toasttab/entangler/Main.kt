package com.toasttab.entangler

import com.toasttab.entangler.cli.Install
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.BufAnalyzer
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Formatting
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.LintAnalyzer
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.SpotlessAnalyzer
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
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
    private val started = Instant.now()
    private val worktrees = Worktrees()
    private val settings = Settings(home, System.getenv())
    private val toolchain = Toolchain(home, ::log)
    private val disk = Disk(FRESH)
    private val baselines = Baselines(home.scratch, disk)
    private val shadows = Shadows(home.scratch, disk)
    private val wirings = Wirings(home, disk, toolchain, { Thread.ofVirtual().name("wiring").start(it) }, ::log)
    private val models = ModuleModels(FRESH, { Thread.ofVirtual().name("classpaths").start(it) }, wirings::of)
    private val host = Host(home, settings, toolchain, wirings, models, baselines, shadows, disk, ::log)
    private val detektLoaders = Loaders(DETEKT_LOADER_LIMIT)
    private val cache = ResultCache(RESULTS_IN_MEMORY)
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system(), ::fail)
    private val spotless = SpotlessAnalyzer(host)
    private val buf = BufAnalyzer(host)
    private val scheduler =
        Scheduler(
            analyzers =
            listOf(
                LintAnalyzer(host),
                DetektAnalyzer("detekt-tr", true, host, detektLoaders),
                DetektAnalyzer("detekt", false, host, detektLoaders),
                buf,
                spotless,
            ),
            cache = cache,
            buildStamp = disk.stamp(home.root.resolve("build/dist/lib/worker.jar")),
            executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("analysis-", 1).factory()),
            stats = stats,
            history = SessionHistory(settings.sessionIdle, InstantSource.system()),
            onError = ::fail,
        )
    private val events = Journal(home.logs, "events")
    private val sessions = Sessions(SESSION_KEPT)
    private val guidance = Guidance(worktrees, wirings, scheduler, sessions, events, settings, stats, home.launcher)
    private val fronts = Fronts(::hook, ::admin, ::timings, ::fail)
    private val updates =
        Updates(home.commit.takeIf { it.exists() }?.readText(), home.update, InstantSource.system()) { mainCommit(home.root) }
    private val howToUpdate = "To update, run: ${home.launcher} update"
    private var collected = Duration.ZERO
    private var statsWritten = Instant.now()

    fun serve() {
        listOf(home.run, home.logs, home.cache, home.scratch).forEach { it.createDirectories() }
        val lock = FileChannel.open(home.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
        if (lock == null) {
            exitProcess(0)
        }
        System.setProperty("java.awt.headless", "true")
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
        fronts.listenUnix(home.socket)
        try {
            fronts.listenHttp(port())
        } catch (failure: Exception) {
            fail("http listener", failure)
        }
        log("ready pid=${ProcessHandle.current().pid()} port=${port()}")
        while (true) {
            Thread.ofVirtual().name("updates").start(updates::refresh)
            Thread.sleep(HOUSEKEEPING)
            if (fronts.mcpConnections.get() == 0 && Duration.between(guidance.lastEvent, Instant.now()) > settings.idleLimit) {
                log("idle exit")
                exitProcess(0)
            }
            scheduler.trim(settings.sessionIdle, settings.sessionLimit)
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

    private fun admin(words: List<String>): String =
        when (words.firstOrNull()) {
            "status" -> status()

            "report" -> Report.render(events.file)

            "stats" -> {
                stats.flush()
                stats.report(words.getOrNull(1)?.toLongOrNull()?.let(Duration::ofHours) ?: STATS_WINDOW)
            }

            "check" -> words.drop(1).joinToString("") { check(Path.of(it)) }

            "format" -> words.drop(1).joinToString("") { format(Path.of(it)) }

            "mode" -> mode(words.getOrNull(1))

            "sync" -> words.getOrNull(1)?.let { sync(Path.of(it)) } ?: "usage: sync <path in the repository>\n"

            "install" -> install(words.drop(1))

            "reinstall" -> reinstall()

            "uninstall" -> uninstall()

            "stop" -> {
                Thread.ofVirtual().start {
                    Thread.sleep(STOP_DELAY)
                    exitProcess(0)
                }
                "stopping\n"
            }

            else -> "commands: status report stats check format sync mode install reinstall uninstall stop\n"
        }

    private fun mode(requested: String?): String {
        val mode = if (requested == null) settings.mode() else settings.mode(requested)
        return if (mode == null) "expected one of ${Mode.entries.joinToString(" ") { it.name.lowercase() }}\n" else "${mode.name.lowercase()}\n"
    }

    private fun hook(event: HookEvent): String {
        val started = monotonic()
        try {
            val reply = guidance.handle(event)
            val difference = if (event.name in SESSION_OPENERS && settings.mode() != Mode.OFF) updates.tell(event.session) else null
            return if (difference == null) reply else Replies.notice(reply, "$difference. $howToUpdate")
        } finally {
            stats.record("hook µs|${event.harness}|${event.name}", monotonic() - started)
            stats.record("sessions active within a minute", sessions.active(ACTIVE).toLong())
        }
    }

    private fun format(file: Path): String {
        val (worktree, relPath) = worktrees.find(file) ?: return outside(file)
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        wirings.need(worktree, relPath)
        val target = Target(worktree, relPath, content)
        val formatters = listOf(spotless::format, buf::format)
        val done =
            when (
                val result =
                    runCatching { formatters.firstNotNullOfOrNull { format -> format(target).takeIf { it != Formatting.NotCovered } } }
                        .getOrElse { return "$relPath: ${it.toString().take(240)}\n" }
            ) {
                null, Formatting.NotCovered -> return "$relPath: no formatter of the build covers this file\n"
                is Formatting.Unable -> return "$relPath: ${result.reason}\n"
                is Formatting.Done -> result
            }
        val changed = done.content != content
        if (changed) {
            file.writeText(done.content)
        }
        if (done.uncorrected.isNotEmpty()) {
            val did = if (changed) "formatted, but" else "left as it is, because"
            return "$relPath: $did formatting cannot correct:\n" + done.uncorrectedLines().joinToString("") { "  $it\n" }
        }
        return if (changed) "$relPath: formatted\n" else "$relPath: already formatted\n"
    }

    private fun check(file: Path): String {
        val (worktree, relPath) = worktrees.find(file) ?: return outside(file)
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        wirings.need(worktree, relPath)
        val analyses = scheduler.submit(Target(worktree, relPath, content))
        return buildString {
            append(relPath).append('\n')
            for ((analyzer, future) in analyses) {
                val analysis = future.get(ANALYSIS_LIMIT.toMinutes(), TimeUnit.MINUTES)
                val source = if (analysis.cached) "cached" else "%.1f ms".format(analysis.took.toMicros() / MICROS_PER_MILLI)
                append("  %-10s %-9s %-9s %s\n".format(analyzer, analysis.outcome, source, analysis.note.orEmpty()))
                analysis.findings.forEach { append("    ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n") }
            }
        }
    }

    private fun timings(path: String, content: String): String {
        val (worktree, relPath) = worktrees.find(Path.of(path))
            ?: return buildJsonObject { put("error", outside(Path.of(path)).trim()) }.toString()
        val start = monotonic()
        val analyses = scheduler.submit(Target(worktree, relPath, content))
        val planned = monotonic()
        val finished = ConcurrentHashMap<String, Duration>()
        analyses.forEach { (analyzer, future) -> future.whenComplete { _, _ -> finished[analyzer] = monotonic() } }
        return buildJsonObject {
            put("path", relPath)
            put("planMicros", (planned - start).toMicros())
            putJsonArray("analyses") {
                for ((analyzer, future) in analyses) {
                    val analysis = future.get(ANALYSIS_LIMIT.toMinutes(), TimeUnit.MINUTES)
                    addJsonObject {
                        put("analyzer", analyzer)
                        put("outcome", analysis.outcome.name)
                        put("cached", analysis.cached)
                        put("runMicros", analysis.took.toMicros())
                        put("totalMicros", ((finished[analyzer] ?: monotonic()) - start).toMicros())
                        put("findings", analysis.findings.size)
                        put("note", analysis.note)
                        putJsonArray("found") { analysis.findings.forEach { add("${it.line}:${it.column} ${it.rule} ${it.message}") } }
                    }
                }
            }
        }.toString()
    }

    private fun status(): String {
        val runtime = Runtime.getRuntime()
        val pools = ManagementFactory.getMemoryPoolMXBeans().associate { it.name to it.usage.used / MEGABYTE }
        return buildString {
            append(
                "pid ${ProcessHandle.current().pid()}, up ${Duration.between(
                    started,
                    Instant.now()
                ).toSeconds()} s, port ${port()}, mode ${settings.mode()}, "
            )
            append("build ${updates.installed?.take(SHORT_COMMIT) ?: "unknown"}\n")
            updates.difference()?.let { append("$it. $howToUpdate\n") }
            append("java ${System.getProperty("java.vm.vendor")} ${Runtime.version()}, ${gc()}\n")
            append("sessions ${sessions.size}, codex connections ${fronts.mcpConnections.get()}, analyzers ${scheduler.ids}, ")
            append("${scheduler.underWay()} jobs under way\n")
            append("kept: ${scheduler.kept().joinToString(", ")}, ${cache.inMemory()}\n")
            append(
                "heap ${(runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE} MB used of ${runtime.totalMemory() / MEGABYTE} MB committed, "
            )
            append("metaspace ${pools["Metaspace"]} MB, threads ${Thread.activeCount()}\n")
            for (repo in worktrees.repos()) {
                append("repository ${repo.main}, ${repo.checkouts().size} worktrees searched for build outputs\n")
                val buildJava = buildJava(repo.main)
                if (buildJava != null && buildJava != Runtime.version().feature()) {
                    append(
                        "  WARNING: this repository builds on Java $buildJava and the worker runs on ${Runtime.version().feature()}; JDK symbols can resolve differently than in the build\n"
                    )
                }
                val worktree = worktrees.at(repo.main) ?: continue
                wirings.describe(worktree).forEach { append("  build $it\n") }
                val wiring = wirings.of(worktree)
                wiring.tools().forEach { (tool, version) ->
                    append("  tool ${tool.key} $version: ${if (toolchain.tool(tool, version) != null) "ready" else "missing"}\n")
                }
                wiring.artifacts().forEach { artifact ->
                    val built = toolchain.built(worktree, artifact)
                    append(
                        "  built $artifact: ${built?.let {
                            "$it (${Files.getLastModifiedTime(it).toInstant()})"
                        } ?: "not built in any worktree"}\n"
                    )
                }
            }
        }
    }

    private fun gc(): String =
        ManagementFactory.getGarbageCollectorMXBeans().joinToString(", ") {
            "${it.name} ${it.collectionCount} collections ${it.collectionTime} ms"
        }

    private fun buildJava(root: Path): Int? =
        root.resolve("gradle/gradle-daemon-jvm.properties").takeIf { it.exists() }?.let { file ->
            file.readText().lineSequence().firstNotNullOfOrNull { line -> line.substringAfter("toolchainVersion=", "").trim().toIntOrNull() }
        }

    private fun sync(path: Path): String {
        val worktree = worktrees.at(path) ?: return outside(path)
        return wirings.sync(worktree)
    }

    private fun install(words: List<String>): String {
        val install = Install(home, port(), USER_HOME)
        install.link()?.let { return "$it\n" }
        val written =
            words.ifEmpty { HARNESSES }.map { harness ->
                when (harness) {
                    "claude" -> install.claude()
                    "codex" -> install.codex()
                    else -> "unknown harness $harness"
                }
            }
        return said(written + STARTS)
    }

    private fun uninstall(): String =
        said(listOf(Install(home, port(), USER_HOME).remove()))

    private fun reinstall(): String =
        said(listOf(Install(home, port(), USER_HOME).refresh()))

    private fun said(results: List<String>): String =
        results.flatMap { it.lines() }.filter(String::isNotEmpty).distinct().joinToString("") { "$it\n" }

    private fun outside(path: Path): String =
        "$path: not in a git checkout with a Gradle wrapper\n"

    private fun port(): Int =
        home.port.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: DEFAULT_PORT.also { home.port.writeText("$it\n") }

    private fun log(message: String) {
        Files.writeString(home.logs.resolve("worker.log"), "${Instant.now()} $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private fun fail(where: String, failure: Throwable) {
        val cause = generateSequence(failure) { it.cause }.last()
        log("error in $where: $failure; cause: $cause; at ${cause.stackTrace.take(6).joinToString(" < ")}")
    }
}

private const val DEFAULT_PORT = 47912
private val HARNESSES = listOf("claude", "codex")
private val USER_HOME: Path = Path.of(System.getProperty("user.home"))
private const val STARTS =
    "entangler now works in every git checkout with a Gradle wrapper at its root. The first time a session changes a file in a " +
        "checkout, its Gradle builds are synced in the background, which takes a minute or two."
private const val DETEKT_LOADER_LIMIT = 2
private const val RESULTS_IN_MEMORY = 4_000
private const val MEGABYTE = 1024 * 1024
private const val MICROS_PER_MILLI = 1_000.0
private val HOUSEKEEPING = Duration.ofSeconds(30)
private val STATS_EVERY = Duration.ofMinutes(10)
private val STATS_WINDOW = Duration.ofHours(24)
private val ACTIVE = Duration.ofMinutes(1)
private val SESSION_KEPT = Duration.ofHours(12)
private val ANALYSIS_LIMIT = Duration.ofMinutes(5)
private val STOP_DELAY = Duration.ofMillis(100)
private const val SHORT_COMMIT = 7
private val SESSION_OPENERS = setOf("SessionStart", "UserPromptSubmit")
