package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Ticker
import com.toasttab.entangler.cli.Install
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Formatting
import com.toasttab.entangler.engine.KtlintAnalyzer
import com.toasttab.entangler.engine.LintAnalyzer
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.RepoChecks
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.ResultStore
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.URGENT
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.session.EventLog
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.readMainCheckout
import com.toasttab.entangler.workspace.readOriginName
import com.toasttab.entangler.workspace.readTreeState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.name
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

internal class Worker(private val home: Home) {
    private val started = System.currentTimeMillis()
    private val worktrees = Worktrees(home)
    private val settings = Settings(home, System.getenv())
    private val toolchain = Toolchain(home, ::log)
    private val disk = Disk()
    private val baselines = Baselines(home.scratch, disk)
    private val shadows = Shadows(home.scratch, disk)
    private val host = Host(home, settings, toolchain, ModuleModels(FRESH_MILLIS) { Thread.ofVirtual().name("classpaths").start(it) }, baselines, shadows, disk, ::log)
    private val detektLoaders = Loaders(DETEKT_LOADER_LIMIT, disk)
    private val cache = ResultCache(openStore(), RESULTS_IN_MEMORY, ::fail)
    private val metrics = Metrics(home.metrics, settings.metricDays, System::currentTimeMillis, ::fail)
    private val pool = Pool("analysis", settings.threads, ::fail)
    private val ktlint = KtlintAnalyzer(host)
    private val scheduler =
        Scheduler(
            analyzers =
                listOf(
                    LintAnalyzer(host),
                    DetektAnalyzer("detekt-tr", true, host, detektLoaders),
                    DetektAnalyzer("detekt", false, host, detektLoaders),
                    ktlint,
                ),
            cache = cache,
            buildStamp = disk.stamp(home.root.resolve("build/dist/lib/worker.jar")),
            pool = pool,
            metrics = metrics,
            history = SessionHistory(settings.sessionIdleMillis, System::currentTimeMillis),
            onError = ::fail,
        )
    private val events = EventLog(home.logs)
    private val sessions = Sessions(TimeUnit.HOURS.toMillis(12), Ticker.systemTicker())
    private val repoChecks = RepoChecks(host, Pool("repo-check", settings.repoCheckThreads, ::fail))
    private val guidance = Guidance(worktrees, scheduler, repoChecks, sessions, events, settings, metrics, home.launcher)
    private val fronts = Fronts(::hook, ::admin, ::timings, ::fail)
    private val updates = Updates(home.commit.takeIf { it.exists() }?.readText(), home.update, System::currentTimeMillis) { mainCommit(home.root) }
    private val howToUpdate = "To update, run: ${home.launcher} update"
    private val idleLimitMillis = TimeUnit.MINUTES.toMillis(System.getenv("ENTANGLER_IDLE_MINUTES")?.toLongOrNull() ?: 120)
    private var collected = 0L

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
                cache.close()
                metrics.close()
            }
        )
        fronts.listenUnix(home.socket)
        try {
            fronts.listenHttp(port(), token())
        } catch (failure: Exception) {
            fail("http listener", failure)
        }
        log("ready pid=${ProcessHandle.current().pid()} port=${port()}")
        while (true) {
            Thread.ofVirtual().name("updates").start(updates::refresh)
            Thread.sleep(HOUSEKEEPING_MILLIS)
            if (fronts.mcpConnections.get() == 0 && System.currentTimeMillis() - guidance.lastEventMillis > idleLimitMillis) {
                log("idle exit")
                exitProcess(0)
            }
            scheduler.trim(settings.sessionIdleMillis, settings.sessionLimit)
            measure()
        }
    }

    private fun measure() {
        val collecting = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime }
        if (System.currentTimeMillis() - guidance.lastEventMillis < HOUSEKEEPING_MILLIS) {
            val runtime = Runtime.getRuntime()
            metrics.record("heap used MB", (runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE)
            metrics.record("collecting ms per half minute", collecting - collected)
        }
        collected = collecting
        metrics.flush()
    }

    private fun admin(words: List<String>): String =
        when (words.firstOrNull()) {
            "status" -> status()
            "report" -> Report.render(events.file)
            "metrics" -> metrics.report(words.getOrNull(1)?.toLongOrNull() ?: METRIC_HOURS)
            "check" -> words.drop(1).joinToString("") { check(Path.of(it)) }
            "format" -> words.drop(1).joinToString("") { format(Path.of(it)) }
            "repo-check" -> words.getOrNull(1)?.let { repoCheck(Path.of(it), words.getOrNull(2) == "reuse") } ?: "usage: repo-check <worktree> [reuse]\n"
            "trim" -> trim(words.getOrNull(1)?.toIntOrNull() ?: 0)
            "mode" -> switch(home.mode, words.getOrNull(1), Mode.entries.map { it.name }, settings.mode().name)
            "detekt" -> switch(home.detektPath, words.getOrNull(1), EnginePath.entries.map { it.name }, settings.detektPath().name)
            "lint" -> switch(home.lintPath, words.getOrNull(1), EnginePath.entries.map { it.name }, settings.lintPath().name)
            "register" -> register(words.drop(1))
            "unregister" -> words.getOrNull(1)?.let { given -> saveRepos(repoEntries().filterNot { it.str("root") == (readMainCheckout(Path.of(given))?.toString() ?: given) }) } ?: "usage: unregister <path in the repository>\n"
            "install" -> install(words.drop(1))
            "reinstall" -> reinstall()
            "uninstall" -> uninstall(words.drop(1))
            "stop" -> {
                Thread.ofPlatform().start {
                    Thread.sleep(100)
                    exitProcess(0)
                }
                "stopping\n"
            }
            else -> "commands: status report metrics check format repo-check trim mode detekt lint register unregister install reinstall uninstall stop\n"
        }

    private fun trim(keep: Int): String {
        scheduler.trim(settings.sessionIdleMillis, keep)
        return "kept: ${scheduler.kept().joinToString(", ")}\n"
    }

    private fun switch(file: Path, requested: String?, allowed: List<String>, current: String): String {
        if (requested == null) {
            return "${current.lowercase()}\n"
        }
        if (requested.uppercase() !in allowed) {
            return "expected one of ${allowed.joinToString(" ") { it.lowercase() }}\n"
        }
        file.writeText("$requested\n")
        settings.refresh()
        return "${requested.lowercase()}\n"
    }

    private fun hook(event: HookEvent): String {
        val started = System.nanoTime()
        try {
            val reply = guidance.handle(event)
            val difference = if (event.name in SESSION_OPENERS && settings.mode() != Mode.OFF) updates.tell(event.session) else null
            return if (difference == null) reply else Replies.notice(reply, "$difference. $howToUpdate")
        } finally {
            metrics.record("hook µs|${event.harness}|${event.name}", (System.nanoTime() - started) / 1_000)
            metrics.record("sessions active within a minute", sessions.active(ACTIVE_MILLIS).toLong())
        }
    }

    private fun format(file: Path): String {
        val (worktree, relPath) = worktrees.find(file) ?: return "$file: not in a registered repository\n"
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        val target = Target(worktree, relPath, content)
        val done =
            when (val result = runCatching { ktlint.format(target) }.getOrElse { return "$relPath: ${it.toString().take(240)}\n" }) {
                is Formatting.Unable -> return "$relPath: ${result.reason}\n"
                is Formatting.Done -> result
            }
        if (done.uncorrected.isNotEmpty()) {
            return "$relPath: left as it is, because formatting cannot correct:\n" +
                done.uncorrected.joinToString("") { "  ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n" }
        }
        if (done.content == content) {
            return "$relPath: already formatted\n"
        }
        file.writeText(done.content)
        return "$relPath: formatted\n"
    }

    private fun check(file: Path): String {
        val (worktree, relPath) = worktrees.find(file) ?: return "$file: not in a registered repository\n"
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        val analyses = scheduler.submit(Target(worktree, relPath, content), URGENT)
        return buildString {
            append(relPath).append('\n')
            for ((analyzer, future) in analyses) {
                val analysis = future.get(5, TimeUnit.MINUTES)
                val source = if (analysis.cached) "cached" else "%.1f ms".format(analysis.micros / 1000.0)
                append("  %-10s %-9s %-9s %s\n".format(analyzer, analysis.outcome, source, analysis.note.orEmpty()))
                analysis.findings.forEach { append("    ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n") }
            }
        }
    }

    private fun repoCheck(directory: Path, reuse: Boolean): String {
        val worktree = worktrees.at(directory) ?: return "$directory: not in a registered repository\n"
        val checks = ConcurrentLinkedQueue<Pair<String, Long>>()
        val started = System.nanoTime()
        val run = if (reuse) repoChecks.current(worktree, URGENT, readTreeState(worktree.root)) else repoChecks.start(worktree, URGENT) { name, micros -> checks += name to micros }
        val analysis = run.get(5, TimeUnit.MINUTES) ?: return "no repo checks are built for ${worktree.root}\n"
        val millis = if (reuse) (System.nanoTime() - started) / 1e6 else analysis.micros / 1000.0
        val notes = listOfNotNull("reused".takeIf { analysis.cached }, analysis.note).joinToString("") { ", $it" }
        return buildString {
            append("repo-check %s %.1f ms, %d findings%s\n".format(analysis.outcome, millis, analysis.findings.size, notes))
            checks.sortedByDescending { it.second }.forEach { (name, micros) -> append("  %8.1f ms  %s\n".format(micros / 1000.0, name)) }
            analysis.findings.take(20).forEach { append("    ${it.rule}: ${it.message.take(200)}\n") }
        }
    }

    private fun timings(path: String, content: String): String {
        val (worktree, relPath) = worktrees.find(Path.of(path)) ?: return buildJsonObject { put("error", "not in a registered repository") }.toString()
        val start = System.nanoTime()
        val analyses = scheduler.submit(Target(worktree, relPath, content), URGENT)
        val planned = System.nanoTime()
        val finished = ConcurrentHashMap<String, Long>()
        analyses.forEach { (analyzer, future) -> future.whenComplete { _, _ -> finished[analyzer] = System.nanoTime() } }
        return buildJsonObject {
            put("path", relPath)
            put("planMicros", (planned - start) / 1_000)
            putJsonArray("analyses") {
                for ((analyzer, future) in analyses) {
                    val analysis = future.get(5, TimeUnit.MINUTES)
                    addJsonObject {
                        put("analyzer", analyzer)
                        put("outcome", analysis.outcome.name)
                        put("cached", analysis.cached)
                        put("runMicros", analysis.micros)
                        put("totalMicros", ((finished[analyzer] ?: System.nanoTime()) - start) / 1_000)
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
            append("pid ${ProcessHandle.current().pid()}, up ${(System.currentTimeMillis() - started) / 1000} s, port ${port()}, mode ${settings.mode()}, detekt ${settings.detektPath()}, lint ${settings.lintPath()}, ")
            append("build ${updates.installed?.take(SHORT_COMMIT) ?: "unknown"}\n")
            updates.difference()?.let { append("$it. $howToUpdate\n") }
            append("java ${System.getProperty("java.vm.vendor")} ${Runtime.version()}, ${gc()}\n")
            append("sessions ${sessions.size}, codex connections ${fronts.mcpConnections.get()}, analyzers ${scheduler.ids}, ")
            append("${settings.threads} threads (${pool.idle()} idle, ${pool.backlog()} jobs waiting)\n")
            append("kept: ${scheduler.kept().joinToString(", ")}, ${results()}\n")
            append("heap ${(runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE} MB used of ${runtime.totalMemory() / MEGABYTE} MB committed, ")
            append("metaspace ${pools["Metaspace"]} MB, threads ${Thread.activeCount()}\n")
            for (repo in worktrees.repos()) {
                append("repository ${repo.main} (${repo.profile.name}), ${repo.donors().size} worktrees searched for build outputs\n")
                val buildJava = buildJava(repo.main)
                if (buildJava != null && buildJava != Runtime.version().feature()) {
                    append("  WARNING: this repository builds on Java $buildJava and the worker runs on ${Runtime.version().feature()}; JDK symbols can resolve differently than in the build\n")
                }
                val worktree = worktrees.at(repo.main) ?: continue
                val profile = repo.profile
                listOfNotNull(profile.detekt?.version, profile.detekt?.composeVersion, profile.lint?.version, profile.ktlint?.version).forEach { key ->
                    append("  tool $key ${toolchain.version(worktree, key)}: ${if (toolchain.tool(worktree, key) != null) "ready" else "missing"}\n")
                }
                listOfNotNull(profile.detekt?.rules, profile.lint?.checks, profile.ktlint?.rules, profile.repoChecks?.distribution).forEach { artifact ->
                    val built = toolchain.built(worktree, artifact)
                    append("  built ${artifact.path}: ${built?.let { "$it (${Instant.ofEpochMilli(Files.getLastModifiedTime(it).toMillis())})" } ?: "not built in any worktree"}\n")
                }
            }
        }
    }

    private fun results(): String =
        cache.inMemory() + cache.rows().let { if (it < 0) "" else ", $it on disk" }

    private fun gc(): String =
        ManagementFactory.getGarbageCollectorMXBeans().joinToString(", ") { "${it.name} ${it.collectionCount} collections ${it.collectionTime} ms" }

    private fun buildJava(root: Path): Int? =
        root.resolve("gradle/gradle-daemon-jvm.properties").takeIf { it.exists() }?.let { file ->
            file.readText().lineSequence().firstNotNullOfOrNull { line -> line.substringAfter("toolchainVersion=", "").trim().toIntOrNull() }
        }

    private fun register(words: List<String>): String {
        val given = words.getOrNull(0) ?: return "usage: register <path in the repository> <profile> [donor main checkout]\n"
        val profile = words.getOrNull(1) ?: return "usage: register <path in the repository> <profile> [donor main checkout]\n"
        val root = readMainCheckout(Path.of(given))?.toString() ?: given
        if (!home.profiles.resolve("$profile.json").exists()) {
            return "no profile named $profile\n"
        }
        val entry =
            buildJsonObject {
                put("root", root)
                put("profile", profile)
                words.getOrNull(2)?.let { put("donorsFrom", it) }
            }
        return saveRepos(repoEntries().filterNot { it.str("root") == root } + entry)
    }

    private fun install(words: List<String>): String {
        val given = words.firstOrNull()?.takeIf { it !in HARNESSES } ?: return "usage: install <path in the repository> [claude] [codex]\n"
        val root = readMainCheckout(Path.of(given)) ?: return "$given is not in a git repository\n"
        val lines = mutableListOf<String>()
        if (repoEntries().none { it.str("root") == root.toString() }) {
            val profile =
                listOfNotNull(readOriginName(root), root.name).firstOrNull { home.profiles.resolve("$it.json").exists() }
                    ?: return "no profile is named for the repository at $root. Register it under one first: register $root <profile>\n"
            register(listOf(root.toString(), profile))
            lines += "registered $root under the $profile profile"
        }
        val install = Install(home, port(), token())
        words.drop(1).ifEmpty { HARNESSES }.forEach { harness ->
            lines +=
                when (harness) {
                    "claude" -> install.claude(root)
                    "codex" -> install.codex(root, donors(root))
                    else -> "unknown harness $harness"
                }
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    private fun uninstall(words: List<String>): String {
        val given = words.firstOrNull() ?: return "usage: uninstall <path in the repository>\n"
        val root = readMainCheckout(Path.of(given)) ?: Path.of(given)
        val removed = Install(home, port(), token()).remove(root, donors(root))
        saveRepos(repoEntries().filterNot { it.str("root") == root.toString() })
        return listOf(removed, "forgot $root").filter(String::isNotEmpty).joinToString("\n", postfix = "\n")
    }

    private fun reinstall(): String {
        val install = Install(home, port(), token())
        return worktrees.repos().map { install.refresh(it.main, it.own()) }.filter { it.isNotEmpty() }.joinToString("\n", postfix = "\n")
    }

    private fun donors(root: Path): List<Path> =
        worktrees.repos().firstOrNull { it.main == root }?.own() ?: listOf(root)

    private fun repoEntries(): List<JsonObject> =
        (home.repos.takeIf { it.exists() }?.let { runCatching { json.parseToJsonElement(it.readText()) }.getOrNull() } as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun saveRepos(entries: List<JsonObject>): String {
        home.repos.parent.createDirectories()
        home.repos.writeText(JsonArray(entries).toString() + "\n")
        worktrees.forget()
        return "registered: ${entries.map { it.str("root") }}\n"
    }

    private fun openStore(): ResultStore? =
        try {
            System.setProperty("org.sqlite.tmpdir", home.scratch.resolve("sqlite").createDirectories().toString())
            ResultStore.open(home.cache, settings.resultTtlMillis, RESULTS_ON_DISK, System::currentTimeMillis)
        } catch (failure: Exception) {
            fail("result store", failure)
            null
        } catch (failure: LinkageError) {
            fail("result store", failure)
            null
        }

    private fun port(): Int =
        home.port.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: DEFAULT_PORT.also { home.port.writeText("$it\n") }

    private fun token(): String {
        if (!home.token.exists()) {
            val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
            home.token.writeText(bytes.joinToString("") { "%02x".format(it) })
            home.token.toFile().setReadable(false, false)
            home.token.toFile().setReadable(true, true)
        }
        return home.token.readText().trim()
    }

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
private const val DETEKT_LOADER_LIMIT = 2
private const val RESULTS_IN_MEMORY = 4_000
private const val RESULTS_ON_DISK = 200_000
private const val MEGABYTE = 1024 * 1024
private const val HOUSEKEEPING_MILLIS = 30_000L
private const val ACTIVE_MILLIS = 60_000L
private const val METRIC_HOURS = 24L
private const val SHORT_COMMIT = 7
private val SESSION_OPENERS = setOf("SessionStart", "UserPromptSubmit")
