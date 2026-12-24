package com.toasttab.entangler

import com.toasttab.entangler.cli.Install
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.KtlintAnalyzer
import com.toasttab.entangler.engine.LintAnalyzer
import com.toasttab.entangler.engine.RepoChecks
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.URGENT
import com.toasttab.entangler.engine.stamp
import com.toasttab.entangler.session.EventLog
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Worktrees
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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

internal class Worker(private val home: Home) {
    private val started = System.currentTimeMillis()
    private val worktrees = Worktrees(home)
    private val settings = Settings(home, System.getenv())
    private val toolchain = Toolchain(home, ::log)
    private val host = Host(home, settings, toolchain, ModuleModels(), Baselines(home.scratch), Shadows(home.scratch), ::log)
    private val scheduler =
        Scheduler(
            analyzers = listOf(KtlintAnalyzer(host), DetektAnalyzer("detekt", false, host), DetektAnalyzer("detekt-tr", true, host), LintAnalyzer(host)),
            cache = ResultCache(home.cache, 4_000),
            buildStamp = stamp(home.root.resolve("build/dist/lib/worker.jar")),
            onError = ::fail,
        )
    private val events = EventLog(home.logs)
    private val sessions = Sessions(TimeUnit.HOURS.toMillis(12))
    private val repoChecks = RepoChecks(host)
    private val guidance = Guidance(worktrees, scheduler, repoChecks, sessions, events, settings)
    private val fronts = Fronts(guidance::handle, ::admin, ::timings, ::fail)
    private val idleLimitMillis = TimeUnit.MINUTES.toMillis(System.getenv("ENTANGLER_IDLE_MINUTES")?.toLongOrNull() ?: 120)

    fun serve() {
        listOf(home.run, home.logs, home.cache, home.scratch).forEach { it.createDirectories() }
        val lock = FileChannel.open(home.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
        if (lock == null) {
            exitProcess(0)
        }
        System.setProperty("java.awt.headless", "true")
        System.setProperty("kotlin.environment.keepalive", "true")
        System.setProperty("android.lint.skip.bytecode.verifier", "true")
        Runtime.getRuntime().addShutdownHook(Thread { home.socket.deleteIfExists() })
        fronts.listenUnix(home.socket)
        try {
            fronts.listenHttp(port(), token())
        } catch (failure: Exception) {
            fail("http listener", failure)
        }
        log("ready pid=${ProcessHandle.current().pid()} port=${port()}")
        while (true) {
            Thread.sleep(30_000)
            if (fronts.mcpConnections.get() == 0 && System.currentTimeMillis() - guidance.lastEventMillis > idleLimitMillis) {
                log("idle exit")
                exitProcess(0)
            }
        }
    }

    private fun admin(words: List<String>): String =
        when (words.firstOrNull()) {
            "status" -> status()
            "report" -> Report.render(events.file)
            "check" -> words.drop(1).joinToString("") { check(Path.of(it)) }
            "repo-check" -> words.getOrNull(1)?.let { repoCheck(Path.of(it)) } ?: "usage: repo-check <worktree>\n"
            "mode" -> switch(home.mode, words.getOrNull(1), Mode.entries.map { it.name }, settings.mode().name)
            "detekt" -> switch(home.detektPath, words.getOrNull(1), EnginePath.entries.map { it.name }, settings.detektPath().name)
            "lint" -> switch(home.lintPath, words.getOrNull(1), EnginePath.entries.map { it.name }, settings.lintPath().name)
            "register" -> register(words.drop(1))
            "unregister" -> saveRepos(repoEntries().filterNot { it.str("root") == words.getOrNull(1) })
            "install" -> install(words.drop(1))
            "uninstall" -> words.getOrNull(1)?.let { root -> Install(home, port(), token()).remove(Path.of(root), donors(Path.of(root))) + "\n" } ?: "usage: uninstall <main checkout>\n"
            "stop" -> {
                Thread.ofPlatform().start {
                    Thread.sleep(100)
                    exitProcess(0)
                }
                "stopping\n"
            }
            else -> "commands: status report check repo-check mode detekt lint register unregister install uninstall stop\n"
        }

    private fun switch(file: Path, requested: String?, allowed: List<String>, current: String): String {
        if (requested == null) {
            return "${current.lowercase()}\n"
        }
        if (requested.uppercase() !in allowed) {
            return "expected one of ${allowed.joinToString(" ") { it.lowercase() }}\n"
        }
        file.writeText("$requested\n")
        return "${requested.lowercase()}\n"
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

    private fun repoCheck(directory: Path): String {
        val worktree = worktrees.at(directory) ?: return "$directory: not in a registered repository\n"
        val checks = ArrayList<Pair<String, Long>>()
        val analysis = repoChecks.run(worktree) { name, micros -> checks += name to micros } ?: return "no repo checks are built for ${worktree.root}\n"
        return buildString {
            append("repo-check %s %.1f ms, %d findings%s\n".format(analysis.outcome, analysis.micros / 1000.0, analysis.findings.size, analysis.note?.let { ", $it" }.orEmpty()))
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
                    }
                }
            }
        }.toString()
    }

    private fun status(): String {
        val runtime = Runtime.getRuntime()
        val pools = ManagementFactory.getMemoryPoolMXBeans().associate { it.name to it.usage.used / MEGABYTE }
        return buildString {
            append("pid ${ProcessHandle.current().pid()}, up ${(System.currentTimeMillis() - started) / 1000} s, port ${port()}, mode ${settings.mode()}, detekt ${settings.detektPath()}, lint ${settings.lintPath()}\n")
            append("java ${System.getProperty("java.vm.vendor")} ${Runtime.version()}, ${gc()}\n")
            append("sessions ${sessions.size}, codex connections ${fronts.mcpConnections.get()}, analyzers ${scheduler.ids}\n")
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

    private fun gc(): String =
        ManagementFactory.getGarbageCollectorMXBeans().joinToString(", ") { "${it.name} ${it.collectionCount} collections ${it.collectionTime} ms" }

    private fun buildJava(root: Path): Int? =
        root.resolve("gradle/gradle-daemon-jvm.properties").takeIf { it.exists() }?.let { file ->
            file.readText().lineSequence().firstNotNullOfOrNull { line -> line.substringAfter("toolchainVersion=", "").trim().toIntOrNull() }
        }

    private fun register(words: List<String>): String {
        val root = words.getOrNull(0) ?: return "usage: register <main checkout> <profile> [donor main checkout]\n"
        val profile = words.getOrNull(1) ?: return "usage: register <main checkout> <profile> [donor main checkout]\n"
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
        val root = words.getOrNull(0)?.let(Path::of) ?: return "usage: install <main checkout> <claude|codex>...\n"
        val install = Install(home, port(), token())
        return words.drop(1).joinToString("\n", postfix = "\n") { harness ->
            when (harness) {
                "claude" -> install.claude(root)
                "codex" -> install.codex(root, donors(root))
                else -> "unknown harness $harness"
            }
        }
    }

    private fun donors(root: Path): List<Path> =
        worktrees.repos().firstOrNull { it.main == root }?.own() ?: listOf(root)

    private fun repoEntries(): List<JsonObject> =
        (home.repos.takeIf { it.exists() }?.let { runCatching { json.parseToJsonElement(it.readText()) }.getOrNull() } as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun saveRepos(entries: List<JsonObject>): String {
        home.repos.parent.createDirectories()
        home.repos.writeText(JsonArray(entries).toString() + "\n")
        return "registered: ${entries.map { it.str("root") }}\n"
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
private const val MEGABYTE = 1024 * 1024
