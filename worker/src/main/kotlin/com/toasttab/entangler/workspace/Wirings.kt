package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Disk
import com.toasttab.entangler.Home
import com.toasttab.entangler.list
import com.toasttab.entangler.long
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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Wirings(
    private val home: Home,
    private val disk: Disk,
    private val toolchain: Toolchain,
    private val refresher: Executor,
    private val log: (String) -> Unit,
) {
    private class View(
        @Volatile var wiring: Wiring,
        @Volatile var checked: Long
    ) {
        val checking = AtomicBoolean()
    }

    private class Attempt(
        val at: Long,
        val running: Boolean,
        val failed: Boolean
    )

    private val views = ConcurrentHashMap<Path, View>()
    private val loaded = Caffeine.newBuilder().maximumSize(MODELS_KEPT).executor(Runnable::run).build<Path, Pair<String, BuildModel>>()
    private val attempts = ConcurrentHashMap<String, Attempt>()
    private val syncing = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true).name("sync").factory())

    fun of(worktree: Worktree): Wiring {
        val view = views.computeIfAbsent(worktree.root) { View(look(worktree, null), System.currentTimeMillis()) }
        if (System.currentTimeMillis() - view.checked >= VIEW_MILLIS && view.checking.compareAndSet(false, true)) {
            refresher.execute {
                try {
                    view.wiring = look(worktree, view.wiring)
                    view.checked = System.currentTimeMillis()
                } finally {
                    view.checking.set(false)
                }
            }
        }
        return view.wiring
    }

    fun need(worktree: Worktree, relPath: String) {
        of(worktree).outdated(relPath, worktree.moduleOf(relPath)).forEach { (build, reason) -> request(worktree, build, reason) }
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
            val model = find(worktree, build).let { (exact, newest) -> exact ?: newest }
            val state = model?.let { "${it.latest().size} projects, synced ${Instant.ofEpochMilli(it.synced)}" } ?: "not synced"
            val attempt = attempts["${worktree.root}|$build"]
            val note =
                when {
                    attempt?.running == true -> ", sync under way"
                    attempt?.failed == true -> ", last sync failed, see ${home.logs.resolve(SYNC_LOG)}"
                    else -> ""
                }
            "${build.ifEmpty { "." }}: $state$note"
        }

    private fun look(worktree: Worktree, last: Wiring?): Wiring {
        val found = builds(worktree.root).associateWith { find(worktree, it) }
        val models = found.values.mapNotNull { (exact, newest) -> exact ?: newest }
        val unsynced = found.filterValues { (exact, _) -> exact == null }.keys.toList()
        if (last != null && last.models == models && last.unsynced == unsynced) {
            return last
        }
        val root = worktree.root
        return Wiring(models, unsynced, { disk.identity(listOf(root.resolve(it))) }, { toolchain.versions(root.resolve(it)) })
    }

    private fun find(worktree: Worktree, build: String): Pair<BuildModel?, BuildModel?> {
        val directory = store(worktree.repo.main, build)
        val files = runCatching { directory.listDirectoryEntries("*.json") }.getOrDefault(emptyList())
        val newest = files.maxByOrNull { it.toFile().lastModified() }?.let(::load)
        val logic = logic(worktree.root, build, newest?.included.orEmpty(), newest?.follows.orEmpty())
        return directory.resolve("$logic.json").takeIf { it in files }?.let(::load) to newest
    }

    private fun load(file: Path): BuildModel? {
        val stamp = disk.stamp(file)
        loaded.getIfPresent(file)?.takeIf { it.first == stamp }?.let { return it.second }
        val model = runCatching { parseObject(file.readText())?.let(WiringReader()::build) }.getOrNull() ?: return null
        loaded.put(file, stamp to model)
        return model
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

    private fun logic(root: Path, build: String, included: List<String>, follows: List<Follow>): String {
        val specs = LOGIC.map { if (build.isEmpty()) it else "$build/$it" } + included
        val tracked = git(root, listOf("ls-files", "-s", "--") + specs).orEmpty()
        val changed =
            git(root, listOf("status", "--porcelain", "--no-renames", "--untracked-files=all", "--") + specs).orEmpty().lineSequence()
                .filter {
                    it.length > PORCELAIN_PREFIX
                }.map { it.substring(PORCELAIN_PREFIX) }.sorted().joinToString("\n") { "$it ${disk.identity(listOf(root.resolve(it)))}" }
        val pinned =
            follows.filter { it.tool in HELD }.map { "${it.catalog}:${it.key}=${toolchain.versions(root.resolve(it.catalog))[it.key]}" }
                .distinct().sorted().joinToString("\n")
        return sha256("$tracked\n$changed\n${disk.identity(listOf(home.syncScript, home.syncLogic))}\n$pinned").take(NAME_LENGTH)
    }

    private fun request(worktree: Worktree, build: String, reason: String) {
        val key = "${worktree.root}|$build"
        val now = System.currentTimeMillis()
        val last = attempts[key]
        if (last != null && (last.running || now - last.at < (if (last.failed) FAILED_REST_MILLIS else REST_MILLIS))) {
            return
        }
        attempts[key] = Attempt(now, running = true, failed = false)
        log("sync of ${worktree.root} ${build.ifEmpty { "." }} asked for: $reason")
        syncing.execute { run(worktree, build) }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun run(worktree: Worktree, build: String): String {
        val root = worktree.root
        val key = "$root|$build"
        val started = System.currentTimeMillis()
        attempts[key] = Attempt(started, running = true, failed = false)
        var failed = true
        val out = home.scratch.resolve("sync/${sha256(key).take(NAME_LENGTH)}")
        val result =
            try {
                out.deleteRecursively()
                out.createDirectories()
                val exit = gradle(root, build, out, offline = true).takeIf { it == 0 } ?: gradle(root, build, out, offline = false)
                if (exit == 0) {
                    ingest(worktree, build, out).also { failed = false }
                } else {
                    "Gradle exit $exit, see ${home.logs.resolve(SYNC_LOG)}"
                }
            } catch (failure: Exception) {
                "failed: $failure"
            } finally {
                try {
                    out.deleteRecursively()
                } catch (_: IOException) {
                }
            }
        attempts[key] = Attempt(started, running = false, failed = failed)
        views.clear()
        val line = "${build.ifEmpty { "." }}: $result in ${(System.currentTimeMillis() - started) / 1000} s"
        log("sync of $root $line")
        return "$line\n"
    }

    private fun gradle(root: Path, build: String, out: Path, offline: Boolean): Int {
        val output = home.logs.resolve(SYNC_LOG)
        Files.writeString(
            output,
            "${Instant.now()} $root ${build.ifEmpty {
                "."
            }}${if (offline) " offline" else ""}\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND
        )
        val command =
            listOf(
                root.resolve(WRAPPER).toString(),
                "-p",
                root.resolve(build).toString(),
                "-I",
                home.syncScript.toString(),
                TASK,
                "-Dentangler.classpath=${home.syncLogic}",
                "-Dentangler.out=$out",
                "-Dentangler.root=$root"
            ) +
                listOf("--no-scan", "--priority", "low", "--console=plain", "-q") + listOfNotNull("--offline".takeIf { offline })
        val builder =
            ProcessBuilder(
                command
            ).directory(
                root.toFile()
            ).redirectErrorStream(
                true
            ).redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile())).redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        builder.environment().putIfAbsent("JAVA_HOME", System.getProperty("java.home"))
        val process = builder.start()
        if (!process.waitFor(SYNC_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            return TIMED_OUT
        }
        return process.exitValue()
    }

    private fun ingest(worktree: Worktree, build: String, out: Path): String {
        val root = worktree.root
        val now = System.currentTimeMillis()
        val reported =
            out.listDirectoryEntries("*.json").mapNotNull { parseObject(it.readText()) }.map { project ->
                JsonObject(
                    project +
                        mapOf(
                            "scriptHash" to JsonPrimitive(project.str("script")?.let { disk.identity(listOf(root.resolve(it))) } ?: NO_SCRIPT),
                            "synced" to JsonPrimitive(now)
                        )
                )
            }
        check(reported.isNotEmpty()) { "Gradle reported no projects" }
        val states =
            runCatching { out.resolve(STATES).listDirectoryEntries("*.json") }.getOrDefault(emptyList())
                .mapNotNull { state -> parseObject(state.readText())?.let { state.name.removeSuffix(".json") to it } }.toMap()
        val follows = follows(root, build, reported, states.values)
        val logic = logic(root, build, reported.firstOrNull { it.str("path") == ":" }?.strings("included").orEmpty(), follows)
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
                put("build", build)
                put("logic", logic)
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
            it != file && now - it.toFile().lastModified() > KEPT_MILLIS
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
                    detekt?.strings("plugins").orEmpty().mapNotNull { plugin ->
                        Tool.COMPOSE_DETEKT.version(plugin)?.let {
                            Tool.COMPOSE_DETEKT to
                                it
                        }
                    }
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
            listOf(if (build.isEmpty()) CATALOG else "$build/$CATALOG", CATALOG).distinct().filter { root.resolve(it).exists() }
                .map { Triple(it, catalogVersions(root.resolve(it)), catalogReferences(root.resolve(it))) }
        return (tools + loaded).mapNotNull { (tool, groups, version) ->
            catalogs.firstNotNullOfOrNull { (catalog, pinned, references) ->
                val keys = references.filterKeys { it in groups }.values.flatten().distinct().filter { pinned[it] == version }
                keys.singleOrNull()?.let { Follow(tool, version, catalog, it) }
            }
        }.distinctBy { listOf(it.tool, it.version, it.catalog, it.key) }
    }

    private fun store(main: Path, build: String): Path =
        home.sync.resolve(
            "${main.name}-${sha256(main.toString()).take(REPO_HASH_LENGTH)}"
        ).resolve(if (build.isEmpty()) ROOT_BUILD else build.replace('/', '+'))
}

internal const val WRAPPER = "gradlew"
private const val TASK = "entanglerModel"
private const val CATALOG = "gradle/libs.versions.toml"
private const val SYNC_LOG = "sync.log"
private const val STATES = "states"

private val HELD = setOf(SPOTLESS, BUF)

private val FETCHED = Regex("/modules-2/files-2\\.1/([^/]+)/[^/]+/([^/]+)/[0-9a-f]+/[^/]+$")
private const val ROOT_BUILD = "root"
private val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")
private val LOGIC = listOf("build.gradle", "build.gradle.kts", "gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc")
private val NOTHING = File("/dev/null")
private const val PORCELAIN_PREFIX = 3
private const val NAME_LENGTH = 16
private const val REPO_HASH_LENGTH = 8
private const val MODELS_KEPT = 6L
private const val VARIANTS_KEPT = 3
private const val VIEW_MILLIS = 60_000L
private const val REST_MILLIS = 1_800_000L
private const val FAILED_REST_MILLIS = 3_600_000L
private const val KEPT_MILLIS = 14 * 24 * 3_600_000L
private const val SYNC_MINUTES = 20L
private const val TIMED_OUT = -1
