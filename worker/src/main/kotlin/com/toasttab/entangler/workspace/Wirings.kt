package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Disk
import com.toasttab.entangler.Home
import com.toasttab.entangler.Refreshed
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.list
import com.toasttab.entangler.long
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.sha256
import com.toasttab.entangler.str
import com.toasttab.entangler.strings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tomlj.Toml
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Wirings(
    private val home: Home,
    private val disk: Disk,
    private val toolchain: Toolchain,
    refresher: Executor,
    private val log: (String) -> Unit,
) {
    private class Attempt(
        val at: Instant,
        val running: Boolean,
        val failed: Boolean,
        val asked: String,
        val said: String?
    ) {
        fun saidFor(asked: String): String? =
            said.takeIf { this.asked == asked }
    }

    class Syncing(
        val elapsed: Duration,
        val usual: Duration?
    )

    private class Found(
        val exact: BuildModel?,
        val newest: BuildModel?,
        val logic: String?
    ) {
        val model = exact ?: newest
    }

    private class Loaded(
        val stamp: String,
        val characters: Int,
        val model: BuildModel
    )

    private val views = Refreshed<Worktree, Wiring>(VIEW, UNUSED, refresher, ::monotonic, ::look)
    private val loaded =
        Caffeine.newBuilder().maximumWeight(MODEL_CHARACTERS_KEPT).weigher<Path, Loaded> { _, it -> it.characters }.executor(Runnable::run)
            .build<Path, Loaded>()
    private val attempts = ConcurrentHashMap<String, Attempt>()
    private val finishing = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val took = ConcurrentHashMap<String, Duration>()
    private val preferred = ConcurrentHashMap<Path, List<String>>()
    private val syncing = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("sync").factory())

    fun of(worktree: Worktree): Wiring =
        views.get(worktree)

    fun need(worktree: Worktree, relPath: String) {
        val module = worktree.moduleOf(relPath)
        outdated(worktree, relPath).forEach { (build, reason) -> request(worktree, build, reason, asked(worktree, build, module)) }
    }

    fun outdated(worktree: Worktree, relPath: String): List<Pair<String, String>> =
        of(worktree).outdated(relPath, worktree.moduleOf(relPath))

    fun underWay(): Int =
        attempts.values.count { it.running }

    fun prefer(worktree: Worktree, tasks: Collection<String>, files: List<String>) {
        val wiring = of(worktree)
        val variants = files.mapNotNull {
            wiring.owner(it)?.lint
        }.distinct().flatMap { lint -> tasks.flatMap { lint.variants[it].orEmpty() } }.distinct()
        if (variants.isNotEmpty()) {
            preferred.merge(worktree.root, variants) { before, asked -> (before + asked).distinct() }
        }
    }

    fun preferred(worktree: Worktree): List<String> =
        preferred[worktree.root].orEmpty()

    fun syncing(worktree: Worktree, relPath: String): Syncing? =
        outdated(worktree, relPath).firstNotNullOfOrNull { (build, _) ->
            val key = key(worktree, build)
            attempts[key]?.takeIf { it.running }?.let { Syncing(Duration.between(it.at, Instant.now()), took[key]) }
        }

    fun settle(worktree: Worktree, relPath: String, limit: Duration): Boolean {
        val under = outdated(worktree, relPath).mapNotNull { (build, _) -> finishing[key(worktree, build)] }
        for (sync in under) {
            try {
                sync.get(limit.toMillis(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            }
        }
        return under.isNotEmpty()
    }

    fun failure(worktree: Worktree, relPath: String): String? {
        if (attempts.values.none { it.said != null }) {
            return null
        }
        val build = of(worktree).owner(relPath)?.build.orEmpty()
        val attempt = attempts[key(worktree, build)]?.takeIf { it.said != null } ?: return null
        return attempt.saidFor(asked(worktree, build, worktree.moduleOf(relPath)))
    }

    fun logicWritten(worktree: Worktree, build: String): Long =
        logicFiles(worktree.root, build, find(worktree, build).newest?.included.orEmpty()).orEmpty()
            .maxOfOrNull { worktree.root.resolve(it).toFile().lastModified() } ?: 0

    private fun key(worktree: Worktree, build: String): String =
        "${worktree.root}|$build"

    private fun asked(worktree: Worktree, build: String, module: String?): String {
        val root = worktree.root
        val logic = find(worktree, build).logic
        val scripts = BUILD_SCRIPTS.map { root.resolve(listOfNotNull(module, it).joinToString("/")) }
        val settings = SETTINGS.map { root.resolve(inBuild(build, it)) }
        val sets = module?.let { runCatching { root.resolve("$it/src").listDirectoryEntries().map { set -> set.name }.sorted() }.getOrNull() }
        return "$logic ${disk.identity(scripts + settings)} $sets"
    }

    fun sync(worktree: Worktree): String {
        val builds = builds(worktree.root)
        if (builds.isEmpty()) {
            return "${worktree.root} has no Gradle wrapper and settings script to sync\n"
        }
        return builds.joinToString("") { build -> syncing.submit<String> { run(worktree, build) }.get() }
    }

    fun describe(worktree: Worktree): List<String> =
        builds(worktree.root).map { build ->
            val model = find(worktree, build).model
            val state = model?.let { "${it.latest().size} projects, synced ${it.synced}" } ?: "not synced"
            val attempt = attempts[key(worktree, build)]
            val note =
                when {
                    attempt?.running == true -> ", sync under way"
                    attempt?.failed == true -> ", last sync failed, see ${home.logs.resolve(SYNC_LOG)}"
                    else -> ""
                }
            "${shown(build)}: $state$note"
        }

    private fun look(worktree: Worktree, last: Wiring?): Wiring {
        val found = builds(worktree.root).associateWith { find(worktree, it) }
        val models = found.values.mapNotNull { it.model }
        val unsynced = found.filterValues { it.exact == null }.keys.toList()
        if (last != null && last.models == models && last.unsynced == unsynced) {
            return last
        }
        val root = worktree.root
        return Wiring(
            models,
            unsynced,
            { disk.identity(listOf(root.resolve(it))) },
            { Instant.ofEpochMilli(root.resolve(it).toFile().lastModified()) },
        )
    }

    private fun find(worktree: Worktree, build: String): Found {
        val directory = store(worktree.repo.main, build)
        val files = runCatching { directory.listDirectoryEntries("*.json") }.getOrDefault(emptyList())
        val newest = files.maxByOrNull { it.toFile().lastModified() }?.let { load(it, build) }
        val logic = logicFiles(worktree.root, build, newest?.included.orEmpty())?.let { logic(worktree.root, it, newest?.follows.orEmpty()) }
        return Found(logic?.let { directory.resolve("$it.json") }?.takeIf { it in files }?.let { load(it, build) }, newest, logic)
    }

    private fun load(file: Path, build: String): BuildModel? {
        val stamp = disk.stamp(file)
        loaded.getIfPresent(file)?.takeIf { it.stamp == stamp }?.let { return it.model }
        val read =
            runCatching {
                val text = file.readText()
                parseObject(text)?.let { Loaded(stamp, text.length, WiringReader().build(build, it)) }
            }.getOrNull() ?: return null
        loaded.put(file, read)
        return read.model
    }

    private fun builds(root: Path): List<String> {
        if (!root.resolve(WRAPPER).exists()) {
            return emptyList()
        }
        val settings = git(root, listOf("ls-files", "--") + SETTINGS.flatMap { listOf(it, "*/$it") }).orEmpty()
        return settings.lineSequence().filter(String::isNotEmpty).map { it.substringBeforeLast('/', "") }.distinct().filter {
            it.isEmpty() ||
                !root.resolve("$it/$WRAPPER").exists()
        }.toList()
    }

    private fun logic(root: Path, files: List<String>, follows: List<Follow>): String {
        val contents = files.joinToString("\n") { "$it ${named(root.resolve(it))}" }
        val pinned =
            follows.map { "${it.catalog}:${it.key}=${toolchain.versions(root.resolve(it.catalog))[it.key]}" }
                .distinct().sorted().joinToString("\n")
        return sha256("$contents\n${disk.identity(listOf(home.syncScript, home.syncLogic))}\n$pinned").take(NAME_LENGTH)
    }

    private fun named(file: Path): String =
        if (file.name in SETTINGS) {
            sha256(disk.text(file).orEmpty().lineSequence().filterNot(INCLUDE::containsMatchIn).joinToString("\n"))
        } else {
            disk.identity(listOf(file))
        }

    private fun logicFiles(root: Path, build: String, included: List<String>): List<String>? {
        val specs = LOGIC.map { inBuild(build, it) } + included.filter { !it.startsWith('/') }
        val listed = git(root, listOf("ls-files", "--cached", "--others", "--exclude-standard", "-z", "--") + specs) ?: return null
        return listed.split(NUL).filter { it.isNotEmpty() && root.resolve(it).isRegularFile() }.distinct().sorted()
    }

    private fun request(worktree: Worktree, build: String, reason: String, asked: String) {
        val key = key(worktree, build)
        val now = Instant.now()
        var mine = false
        attempts.compute(key) { _, last ->
            val rest = if (last?.failed == true) FAILED_REST else REST
            mine = last == null || !(last.running || (last.asked == asked && Duration.between(last.at, now) < rest))
            if (mine) Attempt(now, running = true, failed = false, asked, last?.saidFor(asked)) else last
        }
        if (!mine) {
            return
        }
        log("sync of ${worktree.root} ${shown(build)} asked for: $reason")
        finishing.computeIfAbsent(key) { CompletableFuture() }
        syncing.execute { run(worktree, build, asked) }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun run(worktree: Worktree, build: String, asked: String = ""): String {
        val root = worktree.root
        val key = key(worktree, build)
        val started = Instant.now()
        val before = attempts[key]?.saidFor(asked)
        attempts[key] = Attempt(started, running = true, failed = false, asked, before)
        var failed = true
        var said = before
        val out = home.scratch.resolve("sync/${sha256(key).take(NAME_LENGTH)}")
        val logic = logicFiles(root, build, find(worktree, build).newest?.included.orEmpty()).orEmpty()
        val result =
            try {
                out.deleteRecursively()
                out.createDirectories()
                val offline = gradle(root, build, out, offline = true)
                val ran = if (offline.exit != 0 && OFFLINE in offline.output) gradle(root, build, out, offline = false) else offline
                if (ran.exit == 0) {
                    said = null
                    ingest(worktree, build, out, started, logic).also { failed = false }
                } else {
                    said = wentWrong(ran.output) ?: before
                    "Gradle exit ${ran.exit}, see ${home.logs.resolve(SYNC_LOG)}"
                }
            } catch (failure: Exception) {
                "failed: $failure"
            } finally {
                try {
                    out.deleteRecursively()
                } catch (_: IOException) {
                }
            }
        if (result == null) {
            attempts.remove(key)
        } else {
            attempts[key] = Attempt(started, running = false, failed = failed, asked, said)
        }
        if (!failed) {
            took[key] = Duration.between(started, Instant.now())
        }
        views.clear()
        finishing.remove(key)?.complete(Unit)
        val told = result ?: "a build file changed during the sync, so nothing was stored"
        val line = "${shown(build)}: $told in ${Duration.between(started, Instant.now()).toSeconds()} s"
        log("sync of $root $line")
        return "$line\n"
    }

    private fun gradle(root: Path, build: String, out: Path, offline: Boolean): Ran {
        val output = out.resolveSibling("${out.name}.log")
        val heading = "${Instant.now()} $root ${shown(build)}${if (offline) " offline" else ""}\n"
        val command =
            listOf(root.resolve(WRAPPER).toString(), "-p", root.resolve(build).toString()) +
                syncArguments(home.syncScript, home.syncLogic, out, root) +
                listOf("--no-scan", "--console=plain", "-q") +
                listOfNotNull("--offline".takeIf { offline })
        val builder =
            ProcessBuilder(
                command
            ).directory(
                root.toFile()
            ).redirectErrorStream(
                true
            ).redirectOutput(output.toFile()).redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        builder.environment().putIfAbsent("JAVA_HOME", System.getProperty("java.home"))
        val process = builder.start()
        val exit =
            if (process.waitFor(SYNC_LIMIT.toMinutes(), TimeUnit.MINUTES)) {
                process.exitValue()
            } else {
                process.destroyForcibly()
                TIMED_OUT
            }
        val printed = runCatching { output.readText() }.getOrDefault("")
        output.deleteIfExists()
        Files.writeString(home.logs.resolve(SYNC_LOG), heading + printed, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        return Ran(exit, printed)
    }

    private class Ran(
        val exit: Int,
        val output: String
    )

    private fun wentWrong(output: String): String? =
        output.substringAfterLast(WENT_WRONG, "").substringBefore(TRY).trim().take(FAILURE_LENGTH).takeIf { it.isNotEmpty() }

    private fun ingest(worktree: Worktree, build: String, out: Path, started: Instant, before: List<String>): String? {
        val root = worktree.root
        val now = Instant.now()
        val reported =
            out.listDirectoryEntries("*.json").mapNotNull { parseObject(it.readText()) }.map { project ->
                JsonObject(
                    project +
                        mapOf(
                            "scriptHash" to JsonPrimitive(project.str("script")?.let { disk.identity(listOf(root.resolve(it))) } ?: NO_SCRIPT),
                            "synced" to JsonPrimitive(now.toEpochMilli())
                        )
                )
            }
        check(reported.isNotEmpty()) { "Gradle reported no projects" }
        val states =
            runCatching { out.resolve(STATES).listDirectoryEntries("*.json") }.getOrDefault(emptyList())
                .mapNotNull { state -> parseObject(state.readText())?.let { state.name.removeSuffix(".json") to it } }.toMap()
        val follows = follows(root, build, reported, states.values)
        val included = reported.firstOrNull { it.str("path") == ":" }?.strings("included").orEmpty()
        val files = checkNotNull(logicFiles(root, build, included)) { "git could not list the build logic" }
        val read = files + reported.mapNotNull { it.str("script") } + catalogs(build)
        if (before.any { it !in files } || read.any { root.resolve(it).toFile().lastModified() > started.toEpochMilli() }) {
            return null
        }
        val logic = logic(root, files, follows)
        val directory = store(worktree.repo.main, build).createDirectories()
        val file = directory.resolve("$logic.json")
        val fresh = reported.mapTo(mutableSetOf()) { it.str("dir") to it.str("scriptHash") }
        val stored = file.takeIf { it.exists() }?.let { parseObject(it.readText()) }
        val earlier =
            stored?.list("projects").orEmpty().filterIsInstance<JsonObject>()
                .filter { (it.str("dir") to it.str("scriptHash")) !in fresh }
                .groupBy {
                    it.str("dir")
                }.values.flatMap { variants -> variants.sortedByDescending { it.long("synced") ?: 0 }.take(VARIANTS_KEPT - 1) }
        val named = (reported + earlier).flatMapTo(mutableSetOf(), ::statesOf)
        val model =
            buildJsonObject {
                put(
                    "follows",
                    buildJsonArray {
                        follows.forEach { follow ->
                            addJsonObject {
                                put("tool", follow.tool)
                                put("version", follow.version)
                                put("catalog", follow.catalog)
                                put("key", follow.key)
                            }
                        }
                    },
                )
                put("states", JsonObject((stored?.obj("states").orEmpty() + states).filterKeys { it in named }))
                put("projects", JsonArray(reported + earlier))
            }
        val written = directory.resolve("$logic.json.part")
        written.writeText(model.toString())
        Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        directory.listDirectoryEntries("*.json").filter {
            it != file && Duration.between(Files.getLastModifiedTime(it).toInstant(), now) > KEPT
        }.forEach { it.deleteIfExists() }
        return "${reported.size} projects"
    }

    private fun statesOf(project: JsonObject): List<String> =
        project.obj("spotless")?.list("formats").orEmpty().filterIsInstance<JsonObject>()
            .flatMap { it.list("steps") }.filterIsInstance<JsonObject>().mapNotNull { it.str("state") }

    private fun follows(root: Path, build: String, projects: List<JsonObject>, states: Collection<JsonObject>): List<Follow> {
        val tools =
            projects.flatMapTo(mutableSetOf()) { project ->
                val detekt = project.obj("detekt")
                listOfNotNull(
                    detekt?.str("version")?.let { Tool.DETEKT to it },
                    project.obj("lint")?.str("agp")?.let { Tool.ANDROID_LINT to it },
                ) +
                    detekt?.strings("plugins").orEmpty().mapNotNull(::composeDetektVersion).map { Tool.COMPOSE_DETEKT to it }
            }.map { (tool, version) -> Triple(tool.key, tool.groups, version) }
        val loaded =
            (
                (projects.flatMap { it.obj("spotless")?.strings("lib").orEmpty() } + states.flatMap { it.strings("fetched") }).map {
                    SPOTLESS to
                        it
                } +
                    projects.mapNotNull { it.obj("buf")?.str("exe") }.map { BUF to it }
                )
                .mapNotNullTo(mutableSetOf()) { (tool, file) ->
                    FETCHED.find(file)?.let { Triple(tool, listOf(it.groupValues[1]), it.groupValues[2]) }
                }
        val catalogs =
            catalogs(build).filter { root.resolve(it).exists() }
                .map { catalog -> Toml.parse(root.resolve(catalog)).let { Triple(catalog, catalogVersions(it), catalogReferences(it)) } }
        return (tools + loaded).mapNotNull { (tool, groups, version) ->
            catalogs.firstNotNullOfOrNull { (catalog, pinned, references) ->
                val keys = references.filterKeys { it in groups }.values.flatten().distinct().filter { pinned[it] == version }
                keys.singleOrNull()?.let { Follow(tool, version, catalog, it) }
            }
        }.distinctBy { listOf(it.tool, it.version, it.catalog, it.key) }
    }

    private fun catalogs(build: String): List<String> =
        listOf(inBuild(build, CATALOG), CATALOG).distinct()

    private fun shown(build: String): String =
        build.ifEmpty { "." }

    private fun store(main: Path, build: String): Path =
        home.sync.resolve(
            "${main.name}-${sha256(main.toString()).take(REPO_HASH_LENGTH)}"
        ).resolve(if (build.isEmpty()) ROOT_BUILD else build.replace('/', '+'))
}

internal fun syncArguments(script: Path, logic: Path, out: Path, root: Path): List<String> =
    listOf(
        "-I",
        script.toString(),
        TASK,
        "-Dentangler.classpath=$logic",
        "-Dentangler.out=$out",
        "-Dentangler.root=$root",
        "-Dentangler.stamp=${listOf(script, logic).joinToString("") { if (it.exists()) sha256(it) else "" }}"
    )

internal const val WRAPPER = "gradlew"
private const val TASK = "entanglerModel"

internal const val CATALOG = "gradle/libs.versions.toml"
private const val SYNC_LOG = "sync.log"
private const val STATES = "states"

private val FETCHED = Regex("/modules-2/files-2\\.1/([^/]+)/[^/]+/([^/]+)/[0-9a-f]+/[^/]+$")
private const val ROOT_BUILD = "root"
private val LOGIC = BUILD_SCRIPTS + SETTINGS + listOf("gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc")

private val INCLUDE = Regex("""^\s*include[\s(]""")
private const val NAME_LENGTH = 16
private const val REPO_HASH_LENGTH = 8

private const val MODEL_CHARACTERS_KEPT = 64L * 1024 * 1024
private const val VARIANTS_KEPT = 3
private val VIEW = Duration.ofMinutes(1)
private val REST = Duration.ofMinutes(30)
private val FAILED_REST = Duration.ofHours(1)
private val KEPT = Duration.ofDays(14)
private val SYNC_LIMIT = Duration.ofMinutes(20)
private const val OFFLINE = "offline mode"
private const val WENT_WRONG = "* What went wrong:"
private const val TRY = "* Try:"
private const val FAILURE_LENGTH = 1_200
