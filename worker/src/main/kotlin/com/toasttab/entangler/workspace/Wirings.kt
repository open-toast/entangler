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

package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.CHECKOUT
import com.toasttab.entangler.Disk
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.Kept
import com.toasttab.entangler.Roster
import com.toasttab.entangler.Spans
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.Watch
import com.toasttab.entangler.Watching
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.UNREAD_ONLINE
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.sha256
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tomlj.Toml
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Wirings(
    private val spans: Spans,
    private val home: Home,
    private val disk: Disk,
    private val toolchain: Toolchain,
    private val refresher: Executor,
    private val watching: Watching,
    private val expiry: Scheduler,
    private val runner: SyncRunner,
    private val clock: () -> Instant,
    private val quiet: Duration,
    private val roster: Roster,
    private val log: (String) -> Unit,
    private val synced: (SyncEntry) -> Unit,
    private val git: (root: Path, arguments: List<String>) -> String?,
) {
    @Volatile
    var tally: () -> String? = { null }

    @Volatile
    var renew: (Worktree) -> Unit = {}

    @Volatile
    var wired: (Worktree, Wiring) -> Unit = { _, _ -> }

    private class Attempt(
        val at: Instant,
        val running: Boolean,
        val failed: Boolean,
        val asked: Asked,
        val said: String?,
        val failures: Int,
        val ended: Instant,
        val seen: Map<String, String> = emptyMap(),
        val retried: Boolean = false,
    ) {
        fun saidFor(asked: Asked): String? =
            said.takeIf { this.asked == asked }

        fun failuresFor(asked: Asked): Int =
            if (this.asked == asked) failures else 0

        fun broken(said: String): Attempt =
            Attempt(at, running = false, failed = true, asked, said, failures + 1, at, seen)

        fun under(): Attempt =
            Attempt(at, running = true, failed, asked, said, failures, ended, seen, retried)

        fun retried(): Attempt =
            Attempt(at, running, failed, asked, said, failures, ended, seen, retried = true)

        fun running(at: Instant, asked: Asked): Attempt =
            Attempt(
                at,
                running = true,
                failed = false,
                asked,
                saidFor(asked),
                failuresFor(asked),
                at,
                seen.takeIf {
                    this.asked == asked
                }.orEmpty()
            )

        fun rest(): Duration =
            if (failures == 1 && said?.contains(LOCK_TIMEOUT) == true) LOCKED_REST else FAILED_RESTS[minOf(failures, FAILED_RESTS.size) - 1]

        val due: Boolean = failed && failures < FAILED_RESTS.size

        val forFile: Boolean = asked.own.isNotEmpty()
    }

    class Failed(
        val root: Path,
        val build: String,
        val at: Instant,
        val why: String?,
        val next: Instant,
        val retried: Boolean,
        val rests: Boolean,
    ) {
        val told: String =
            "failed at ${at.truncatedTo(ChronoUnit.SECONDS)}${why?.let { " ($it)" }.orEmpty()} and is tried again " +
                when {
                    retried -> "at ${next.truncatedTo(ChronoUnit.SECONDS)}$SOONER"
                    rests -> "for a file of the build changed or checked after ${next.truncatedTo(ChronoUnit.SECONDS)}$SOONER"
                    else -> "only for a file of the build changed or checked"
                }
    }

    private data class Asked(
        val logic: String?,
        val own: String
    )

    private class Standing(
        val asked: Asked,
        val at: Instant,
        val reasons: Map<String, String>
    )

    private class Running(
        val started: Instant,
        val before: List<String>,
        val stop: CompletableFuture<Unit> = CompletableFuture(),
        val own: MutableMap<String, String> = ConcurrentHashMap(),
        var seen: Map<String, String> = emptyMap(),
        var recent: Map<String, Pair<String, String>> = emptyMap(),
        var properties: Map<String, String> = emptyMap(),
        val done: CompletableFuture<Unit> = CompletableFuture(),
    )

    /**
     * Hold this object's monitor even for reads. Requests and running syncs share the queue.
     */
    private class Line(
        var waiting: Boolean = false,
        var running: Running? = null,
        var follow: String? = null
    ) {
        val wanted: MutableMap<String, String> = LinkedHashMap()

        var held: (() -> Unit)? = null

        var turn = 0

        var hurried = false

        var before: Attempt? = null

        var ask: Pair<String, Instant>? = null

        var moved: String? = null
    }

    class Syncing(
        val elapsed: Duration,
        val usual: Duration?,
        val pending: Any,
        val held: String? = null,
    ) {
        fun whenEnded(then: () -> Unit): Boolean =
            (pending as? CompletableFuture<*>)?.thenRun(then) != null
    }

    private class Found(
        val newest: BuildModel?,
        exact: Lazy<BuildModel?>,
        logic: Lazy<String?>,
        files: Lazy<List<String>?>,
    ) {
        val exact by exact
        val logic by logic
        val files by files
        val model by lazy { this.exact ?: newest }
    }

    private class Loaded(
        val stamp: String,
        val characters: Int,
        val model: BuildModel?
    )

    private class Watched(
        val watch: Watch
    ) {
        @Volatile
        var whole = false

        @Volatile
        var logic = Logic(emptySet(), emptySet(), emptySet(), emptySet())

        val needed = ConcurrentHashMap<String, String>()

        val looking = AtomicInteger()

        val looks = AtomicInteger()
    }

    private data class Listing(
        val worktree: Worktree,
        val look: Int,
        val build: String,
        val included: List<String>
    )

    private class Logic(
        val builds: Set<Path>,
        val plugins: Set<Path>,
        val trees: Set<Path>,
        val stores: Set<Path>
    ) {
        fun holds(entry: Path): Boolean {
            val name = entry.name
            val directory = entry.parent
            return trees.any { entry.startsWith(it) } ||
                entry in plugins ||
                (directory in builds && name in LOGIC_NAMES) ||
                (directory in plugins && PLUGIN_ENDINGS.any(name::endsWith)) ||
                (directory in stores && name.endsWith(MODEL_ENDING))
        }
    }

    private val watched = ConcurrentHashMap<Worktree, Watched>()

    private val relooked = Fresh<Pair<Worktree, Path?>, Unit>(spans, Duration.ZERO)

    private val listings = Fresh<Listing, List<String>?>(spans, Duration.ZERO)

    private val unanswered = ConcurrentHashMap.newKeySet<Worktree>()
    private val views =
        Kept<Worktree, Wiring>(UNUSED, ::monotonic, expiry, ::look) { worktree -> watched.remove(worktree)?.watch?.close() }
    private val loaded =
        Caffeine
            .newBuilder()
            .maximumWeight(MODEL_CHARACTERS_KEPT)
            .weigher<Path, Loaded> { _, loaded -> loaded.characters }
            .executor(Runnable::run)
            .build<Path, Loaded>()
    private val attempts = ConcurrentHashMap<String, Attempt>()
    private val lines = ConcurrentHashMap<String, Line>()
    private val finishing = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val took = ConcurrentHashMap<String, Duration>()
    private val retries = ConcurrentHashMap<String, Future<*>>()

    private val unreadOnline = ConcurrentHashMap.newKeySet<String>()

    private val behindhand = ConcurrentHashMap<String, Int>()

    private val preferred = ConcurrentHashMap<Path, List<String>>()

    private val queue = ArrayDeque<String>()

    private val rested = ConcurrentHashMap<String, Instant>()

    private val standing = ConcurrentHashMap<String, Standing>()
    private val sightings = Sightings(clock)

    private val restored = ConcurrentHashMap.newKeySet<String>()

    private val marked = ConcurrentHashMap<Path, Instant>()
    private val syncing = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("sync").factory())

    private fun counted(root: Path, arguments: List<String>): String? {
        spans.current()?.count(GIT_STARTED)
        return git(root, arguments)
    }

    @OptIn(ExperimentalPathApi::class)
    fun clear() {
        home.scratch.resolve(SYNC_OUTPUT).deleteRecursively()
    }

    fun of(worktree: Worktree): Wiring {
        val wiring = views.get(worktree)
        if (unanswered.remove(worktree)) {
            views.changed(worktree)
        }
        wired(worktree, wiring)
        return wiring
    }

    fun known(worktree: Worktree): Wiring? =
        views.known(worktree)

    fun need(worktree: Worktree, relPath: String) {
        val file = worktree.root.resolve(relPath)
        val looked = views.known(worktree) != null
        if (!looked) {
            disk.changed(file)
            toolchain.changed(file)
            views.changed(worktree)
        }
        of(worktree)
        val watching = watched[worktree]
        watching?.needed?.put(worktree.moduleOf(relPath).orEmpty(), relPath)
        val logic = watching?.logic?.holds(file) == true
        if (watching == null || !watching.whole || logic) {
            relooked.get(worktree to file.takeIf { logic }) {
                if (looked) {
                    views.changed(worktree)
                }
            }
            if (looked) {
                disk.changed(file)
                toolchain.changed(file)
            }
        }
        reread(worktree, relPath)
        due(worktree, relPath).forEach { (build, reason) -> request(worktree, build, relPath, reason) }
    }

    fun ask(worktree: Worktree, relPath: String) {
        watched[worktree]?.needed?.put(worktree.moduleOf(relPath).orEmpty(), relPath)
        due(worktree, relPath).forEach { (build, reason) -> request(worktree, build, relPath, reason) }
    }

    private fun reread(worktree: Worktree, relPath: String) {
        val owner = of(worktree).owner(relPath)
        val scripts = listOfNotNull(owner?.script) + own(owner?.build.orEmpty(), worktree.moduleOf(relPath))
        for (script in scripts.distinct()) {
            val file = worktree.root.resolve(script)
            val remembered = disk.stamp(file)
            disk.changed(file)
            if (disk.stamp(file) != remembered) {
                quietly { log("$script of ${worktree.root} was written since it was last read, and is read again for $relPath") }
            }
        }
    }

    private fun changed(worktree: Worktree, entry: Path?) {
        if (entry == null) {
            disk.changed()
            toolchain.changed()
        } else {
            disk.changed(entry)
            toolchain.changed(entry)
        }
        views.changed(worktree)
    }

    private fun told(worktree: Worktree, entry: Path?) {
        val watching = watched[worktree] ?: return
        if (entry != null && !watching.logic.holds(entry)) {
            return
        }
        changed(worktree, entry)
        if (watching.looking.getAndIncrement() == 0) {
            refresher.execute { follow(worktree, watching) }
        }
    }

    private fun follow(worktree: Worktree, watching: Watched) {
        try {
            do {
                watching.looking.set(1)
                try {
                    watching.needed.values.toList().forEach { relPath ->
                        due(worktree, relPath).forEach { (build, reason) -> request(worktree, build, relPath, reason) }
                    }
                } catch (failure: Exception) {
                    quietly { log("look at ${worktree.root} after a change failed: $failure") }
                }
            } while (!watching.looking.compareAndSet(1, 0))
        } catch (failure: Throwable) {
            watching.looking.set(0)
            throw failure
        }
    }

    fun outdated(worktree: Worktree, relPath: String): List<Pair<String, String>> =
        of(worktree).outdated(relPath, worktree.moduleOf(relPath))

    fun there(worktree: Worktree, relPath: String, moment: Instant): Boolean? =
        sightings.there(worktree.root.resolve(relPath), moment)

    private fun due(worktree: Worktree, relPath: String): List<Pair<String, String>> {
        val wiring = of(worktree)
        val outdated = wiring.outdated(relPath, worktree.moduleOf(relPath))
        val listing = roster.analyzers.firstNotNullOfOrNull { it.tooling.listing(wiring, relPath) } ?: return outdated
        if (there(worktree, relPath, listing.project.began) != false) {
            return outdated
        }
        val task = listing.project.named(listing.task)
        val listed = "$task listed the files it reads as the build was configured, when $relPath is not known to have been there"
        return (outdated + (listing.project.build to listed)).distinctBy { it.first }
    }

    fun rescripted(worktree: Worktree, relPath: String, origin: Path): Boolean {
        val script = of(worktree).rescripted(relPath) ?: return false
        val root = worktree.buildRoots().firstOrNull(origin::startsWith) ?: worktree.root
        val there = root.resolve(script)
        val written = origin.resolve(MODEL_MARKER).toFile().lastModified()
        val differs = root != worktree.root && runCatching { Files.mismatch(there, worktree.root.resolve(script)) != -1L }.getOrDefault(true)
        return differs || written < there.toFile().lastModified()
    }

    fun running(worktree: Worktree): Boolean =
        lines.any { (key, line) -> key.startsWith("${worktree.root}|") && synchronized(line) { line.running != null } }

    fun underWay(): Int =
        attempts.values.count { it.running }

    fun prefer(worktree: Worktree, tasks: Map<String, Set<String>>, files: List<String>) {
        val wiring = of(worktree)
        val variants =
            files
                .mapNotNull { wiring.owner(it) }
                .distinct()
                .flatMap { project ->
                    tasks.flatMap { (task, analyzers) -> analyzers.flatMap { roster.of(it)?.standIn?.variants(project, task).orEmpty() } }
                }
                .distinct()
        if (variants.isNotEmpty()) {
            preferred.merge(worktree.root, variants) { before, asked -> (before + asked).distinct() }
        }
    }

    fun preferred(worktree: Worktree): List<String> =
        preferred[worktree.root].orEmpty()

    fun syncing(worktree: Worktree, relPath: String): Syncing? =
        due(worktree, relPath).firstNotNullOfOrNull { (build, _) ->
            val key = key(worktree, build)
            attempts[key]
                ?.takeIf { it.running }
                ?.let {
                    Syncing(
                        Duration.between(it.at, clock()),
                        took[key],
                        finishing[key] ?: it.at,
                        waiting(key)?.let { ahead ->
                            held(key, ahead)
                        }
                    )
                }
        }

    fun settle(worktree: Worktree, relPath: String, limit: Duration): Boolean {
        val builds = due(worktree, relPath).map { (build, _) -> key(worktree, build) }
        builds.forEach(::hurry)
        val under = builds.mapNotNull { finishing[it] }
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
        val module = worktree.moduleOf(relPath)
        return attempt.said.takeIf { covers(attempt, asked(worktree, find(worktree, build), build, module), worktree.root, build, module) }
    }

    fun failed(worktree: Worktree, relPath: String): Failed? {
        if (attempts.values.none { it.failed }) {
            return null
        }
        val build = of(worktree).owner(relPath)?.build.orEmpty()
        val attempt = attempts[key(worktree, build)]?.takeIf { it.failed && !it.running } ?: return null
        val asked = asked(worktree, find(worktree, build), build, worktree.moduleOf(relPath))
        val covered = covers(attempt, asked, worktree.root, build, worktree.moduleOf(relPath))
        return if (covered) failed(worktree.root, build, attempt, rests = true) else null
    }

    private fun covers(attempt: Attempt, asked: Asked, root: Path, build: String, module: String?): Boolean =
        attempt.asked == asked ||
            (
                attempt.failed &&
                    attempt.asked.logic == asked.logic &&
                    own(build, module).all { script -> attempt.seen[script]?.let { it == disk.held(root.resolve(script)) } == true }
                )

    private fun how(root: Path, file: String, running: Running): String {
        val was = running.seen[file] ?: running.recent[file]?.first ?: return "it is dated after the sync began"
        val now = disk.held(root.resolve(file))
        return if (was == now) "it holds something else" else "the file system says of it ${disk.differing(was, now)}"
    }

    private fun note(root: Path, build: String, running: Running) {
        val listed = counted(root, listOf("ls-files", "-z", "--") + BUILD_SCRIPTS.flatMap { listOf(it, "*/$it") }).orEmpty()
        val modules = listed.split(NUL).filter(String::isNotEmpty).map { it.substringBeforeLast('/', "") } + running.own.keys
        val scripts = modules.distinct().flatMap { own(build, it.ifEmpty { null }) } + own(build, null) + running.before + catalogs(build)
        val seen = mutableMapOf<String, String>()
        val recent = mutableMapOf<String, Pair<String, String>>()
        for (script in scripts.distinct()) {
            val file = root.resolve(script)
            val settled = disk.settled(file)
            if (settled != null) {
                seen[script] = settled
            } else {
                val held = disk.held(file)
                val named = runCatching { sha256(file) }.getOrNull()
                if (held != null && named != null) {
                    recent[script] = held to named
                }
            }
        }
        running.seen = seen
        running.recent = recent
    }

    private fun properties(root: Path, directories: List<String>): Map<String, String> =
        directories
            .map { inBuild(it, MODULE_PROPERTIES) }
            .distinct()
            .mapNotNull { file -> disk.settled(root.resolve(file))?.let { file to it } }
            .toMap()

    private fun altered(root: Path, file: String, running: Running): Boolean {
        val path = root.resolve(file)
        val seen = running.seen[file]
        val recent = running.recent[file]
        return when {
            seen != null -> seen != disk.held(path)
            recent != null -> recent.first != disk.held(path) || recent.second != runCatching { sha256(path) }.getOrNull()
            else -> written(root, listOf(file), running.started)
        }
    }

    fun failed(): List<Failed> =
        attempts.entries
            .filter { (_, attempt) -> attempt.failed && !attempt.running }
            .map { (key, attempt) -> failed(Path.of(key.substringBeforeLast('|')), key.substringAfterLast('|'), attempt, attempt.forFile) }
            .sortedBy { "${it.root} ${it.build}" }

    private fun failed(root: Path, build: String, attempt: Attempt, rests: Boolean): Failed =
        Failed(
            root,
            shown(build),
            attempt.ended,
            attempt.said?.lineSequence()?.first(),
            attempt.ended.plus(attempt.rest()),
            attempt.retried,
            rests,
        )

    private fun key(worktree: Worktree, build: String): String =
        "${worktree.root}|$build"

    private fun module(key: String, module: String?): String =
        "$key|${module.orEmpty()}"

    private fun left(left: Standing): String =
        "which the sync asked for at ${left.at.truncatedTo(ChronoUnit.SECONDS)} left as it is, so none is asked for until what a " +
            "sync reads for it changes"

    fun standing(worktree: Worktree, relPath: String): String? {
        val module = worktree.moduleOf(relPath)
        return due(worktree, relPath).firstNotNullOfOrNull { (build, reason) ->
            left(worktree, build, module, asked(worktree, find(worktree, build), build, module))
                ?.takeIf { reason in it.reasons }
                ?.let { "$reason, ${left(it)}" }
        }
    }

    private fun left(worktree: Worktree, build: String, module: String?, asked: Asked): Standing? {
        val name = module(key(worktree, build), module)
        synchronized(standing) {
            standing[name]?.let { return it.takeIf { kept -> kept.asked == asked } }
            val logic = asked.logic ?: return null
            if (!restored.add("$name|$logic")) {
                return null
            }
            val file = stood(worktree, build, logic)
            val model = StoredStanding.storedAs(modelOf(file))
            val stored = StoredStanding.read(file)[name]?.takeIf { it.own == asked.own && it.model == model } ?: return null
            val at = runCatching { Instant.parse(stored.at) }.getOrNull() ?: return null
            return Standing(asked, at, stored.reasons).also { standing[name] = it }
        }
    }

    private fun stood(worktree: Worktree, build: String, logic: String): Path =
        store(worktree.repo.main, build).resolve("$logic$STANDING")

    private fun modelOf(stood: Path): Path =
        stood.resolveSibling(stood.name.removeSuffix(STANDING) + JSON)

    private fun stand(worktree: Worktree, build: String, relPath: String, asked: Asked, at: Instant) {
        val name = module(key(worktree, build), worktree.moduleOf(relPath))
        val before = standing[name]?.takeIf { it.asked == asked }?.reasons.orEmpty()
        val left =
            (before.values + relPath)
                .distinct()
                .flatMap { file -> due(worktree, file).filter { it.first == build }.map { it.second to file } }
                .toMap()
        synchronized(standing) {
            if (left.isEmpty()) {
                standing.remove(name)
            } else {
                standing[name] = Standing(asked, at, left)
            }
            asked.logic?.let { keep(stood(worktree, build, it), name, standing[name]) }
        }
    }

    private fun keep(file: Path, name: String, left: Standing?) {
        val others = StoredStanding.read(file) - name
        val model = StoredStanding.storedAs(modelOf(file)).orEmpty()
        val all = if (left == null) others else others + (name to StoredStanding(left.asked.own, left.at.toString(), left.reasons, model))
        quietly { if (all.isEmpty()) file.deleteIfExists() else StoredStanding.write(file, all) }
    }

    private fun asked(worktree: Worktree, found: Found, build: String, module: String?): Asked {
        val root = worktree.root
        val sets = module?.let { runCatching { root.resolve("$it/src").listDirectoryEntries().map { set -> set.name }.sorted() }.getOrNull() }
        return Asked(found.logic, "${disk.identity(own(build, module).map(root::resolve))} $sets")
    }

    private fun own(build: String, module: String?): List<String> =
        BUILD_SCRIPTS.map { listOfNotNull(module, it).joinToString("/") } + SETTINGS.map { inBuild(build, it) }

    private fun changed(running: Running, root: Path, found: Found, asked: Asked, build: String, module: String?): Boolean {
        val named = running.own.putIfAbsent(module.orEmpty(), asked.own)
        val files = found.files.orEmpty()
        return (named != null && named != asked.own) ||
            running.before.any { it !in files } ||
            (files + catalogs(build) + own(build, module)).any { altered(root, it, running) }
    }

    private fun behind(root: Path, build: String, reported: List<ProjectReport>, started: Instant): Boolean {
        var found = false
        for (project in reported) {
            val script = project.script?.let(root::resolve)?.takeIf { it.exists() } ?: continue
            val held = sha256(script.readBytes())
            if (project.read != null && project.read != held) {
                found = true
                log(
                    "sync of $root ${shown(build)} began at $started: Gradle read ${project.script} as ${project.read.take(SHOWN_HASH)}, " +
                        "and the checkout has held ${held.take(SHOWN_HASH)} since ${script.getLastModifiedTime().toInstant()}"
                )
            }
        }
        return found
    }

    private fun rewritten(root: Path, build: String, found: Found, running: Running): Set<String>? {
        val projects = found.model?.latest() ?: return null
        val files = logicFiles(root, build, found.newest?.included.orEmpty()) ?: return null
        val kept = projects.map { inBuild(it.dir, MODULE_PROPERTIES) }.all { running.properties[it] == disk.held(root.resolve(it)) }
        if (files != running.before || !kept || (files + catalogs(build)).any { altered(root, it, running) }) {
            return null
        }
        return projects
            .filter { project -> project.script?.let { altered(root, it, running) || !root.resolve(it).exists() } == true }
            .mapTo(sortedSetOf()) { it.path }
            .takeIf { it.isNotEmpty() }
    }

    private fun written(root: Path, files: List<String>, since: Instant): Boolean =
        files.any { root.resolve(it).toFile().lastModified() > since.toEpochMilli() }

    fun sync(worktree: Worktree): String {
        val builds = builds(worktree.root) ?: return "$UNLISTED ${worktree.root} has, so nothing is synced\n"
        if (builds.isEmpty()) {
            return "${worktree.root} has no Gradle wrapper and settings script to sync\n"
        }
        return builds.joinToString("") { build ->
            val submitted =
                synchronized(queue) {
                    syncing.submit<String> { run(worktree, build, null, followUp = false) }.also { queue += key(worktree, build) }
                }
            submitted.get()
        }
    }

    fun describe(worktree: Worktree): List<String> =
        (builds(worktree.root) ?: return listOf("$UNLISTED it has")).map { build ->
            val model = find(worktree, build).model
            val state = model?.let { "${it.latest().size} projects, synced ${it.synced}" } ?: "not synced"
            val attempt = attempts[key(worktree, build)]
            val note =
                when {
                    attempt?.running == true -> ", sync under way"

                    attempt?.failed == true ->
                        ", last sync ${failed(worktree.root, build, attempt, attempt.forFile).told}, see ${home.logs.resolve(SYNC_LOG)}"

                    else -> ""
                }
            "${shown(build)}: $state$note"
        }

    fun routes(): List<String> =
        runner.routes() + queued()

    private fun queued(): List<String> {
        val states =
            lines.entries.map { (key, line) ->
                Triple(
                    key,
                    synchronized(line) { line.waiting },
                    synchronized(line) {
                        line.running !=
                            null
                    }
                )
            }
        val running = states.firstOrNull { it.third }?.first
        val behind = running?.let { "the sync of ${built(it)}" } ?: "a sync that is about to begin"
        return states
            .filter { it.second }
            .map { (key, _, _) -> "sync of ${built(key)}: asked for at ${attempts[key]?.at}, waiting behind $behind" }
            .sorted()
    }

    private fun built(key: String): String =
        "${key.substringBeforeLast('|')} ${shown(key.substringAfterLast('|'))}"

    private fun look(worktree: Worktree, last: Wiring?): Wiring {
        val builds = builds(worktree.root)
        if (builds == null) {
            unanswered += worktree
            return last ?: Wiring(spans, emptyList(), emptyList(), roster, unlisted = true, { NO_SCRIPT }) { Instant.EPOCH }
        }
        watch(worktree, builds, last?.models.orEmpty())
        watched[worktree]?.looks?.incrementAndGet()
        val found = builds.associateWith { find(worktree, it) }
        watch(worktree, builds, found.values.mapNotNull { it.newest })
        val models = found.values.mapNotNull { it.model }
        val unsynced = found.filterValues { it.exact == null }.keys.toList()
        if (last != null && last.models == models && last.unsynced == unsynced) {
            return last
        }
        val root = worktree.root
        return Wiring(
            spans,
            models,
            unsynced,
            roster,
            { disk.identity(listOf(root.resolve(it))) },
            { Instant.ofEpochMilli(root.resolve(it).toFile().lastModified()) },
        )
    }

    /**
     * Watch the last known inputs before reading the build logic or edits during the read can go unnoticed. Update the watch
     * afterward with the inputs the read found.
     */
    private fun watch(worktree: Worktree, builds: List<String>, models: List<BuildModel>) {
        val root = worktree.root
        val roots = builds.mapTo(mutableSetOf()) { root.resolve(it).normalize() }
        val catalogs = models.flatMap { it.follows }.mapNotNull { root.resolve(it.catalog).normalize().parent }
        val plugins = roots.mapTo(mutableSetOf()) { it.resolve(PLUGINS) } + catalogs
        val included = models.flatMap { it.included }.filter { !it.startsWith('/') }.map { root.resolve(it).normalize() }
        val trees = roots.mapTo(mutableSetOf()) { it.resolve(BUILD_SOURCES) } + included
        val stores = builds.mapTo(mutableSetOf()) { store(worktree.repo.main, it) }
        val watching = watched.computeIfAbsent(worktree) { Watched(this.watching.watch(::passedOver) { entry -> told(worktree, entry) }) }
        watching.logic = Logic(roots, plugins, trees, stores)
        watching.whole = watching.watch.cover(roots + plugins + stores, trees)
    }

    private fun passedOver(directory: Path): Boolean =
        directory.name.startsWith('.') || (directory.name == OUTPUTS && BUILD_SCRIPTS.any { directory.resolveSibling(it).exists() })

    private fun find(worktree: Worktree, build: String): Found {
        val directory = store(worktree.repo.main, build)
        val files = runCatching { directory.listDirectoryEntries("*.json") }.getOrDefault(emptyList())
        if (files.isNotEmpty()) {
            used(directory.parent, worktree.repo.main)
        }
        val newest = files.maxByOrNull { it.toFile().lastModified() }?.let { load(it, build) }
        val logicFiles = lazy { listed(worktree, build, newest?.included.orEmpty()) }
        val logic =
            lazy { logicFiles.value?.let { logic(worktree.root, it, newest?.follows.orEmpty(), watched[worktree]?.whole != true) } }
        val stored = lazy { logic.value?.let { directory.resolve("$it.json") }?.takeIf { it in files }?.let { load(it, build) } }
        return Found(newest, if (files.isEmpty()) lazyOf(null) else stored, logic, logicFiles)
    }

    private fun used(repository: Path, main: Path) {
        val now = clock()
        val last = marked[repository]
        if (last != null && Duration.between(last, now) < MARK_EVERY) {
            return
        }
        marked[repository] = now
        try {
            repository.resolve(CHECKOUT).writeText(main.toString())
        } catch (_: IOException) {
            marked.remove(repository)
        }
    }

    private fun current(stored: StoredModel?): StoredModel? =
        stored?.takeIf { it.format == MODEL_FORMAT }

    private fun load(file: Path, build: String): BuildModel? {
        val stamp = disk.stamp(file)
        loaded.getIfPresent(file)?.takeIf { it.stamp == stamp }?.let { return it.model }
        val attempt =
            runCatching {
                val text = file.readText()
                val model = current(StoredModel.read(text))?.let { WiringReader(roster.parsers).build(build, it) }
                Loaded(stamp, if (model == null) 1 else text.length, model)
            }
        val read = attempt.getOrNull() ?: return null
        loaded.put(file, read)
        return read.model
    }

    private fun builds(root: Path): List<String>? {
        if (!root.resolve(WRAPPER).exists()) {
            return emptyList()
        }
        val settings = counted(root, listOf("ls-files", "--") + SETTINGS.flatMap { listOf(it, "*/$it") }) ?: return null
        return settings
            .lineSequence()
            .filter(String::isNotEmpty)
            .map { it.substringBeforeLast('/', "") }
            .distinct()
            .filter {
                it.isEmpty() ||
                    !root.resolve("$it/$WRAPPER").exists()
            }
            .toList()
    }

    private fun logic(root: Path, files: List<String>, follows: List<Follow>, afresh: Boolean): String {
        if (afresh) {
            for (file in (files + follows.map { it.catalog }).map(root::resolve)) {
                disk.changed(file)
                toolchain.changed(file)
            }
        }
        val contents = files.joinToString("\n") { "$it ${named(root.resolve(it))}" }
        val pinned =
            follows
                .map { "${it.catalog}:${it.key}=${toolchain.versions(root.resolve(it.catalog))[it.key]}" }
                .distinct()
                .sorted()
                .joinToString("\n")
        return sha256("$contents\n${disk.identity(listOf(home.syncScript) + home.syncJars())}\n$pinned").take(NAME_LENGTH)
    }

    private fun named(file: Path): String =
        if (file.name in SETTINGS) {
            sha256(disk.text(file).orEmpty().lineSequence().filterNot(INCLUDE::containsMatchIn).joinToString("\n"))
        } else {
            disk.identity(listOf(file))
        }

    private fun logicFiles(root: Path, build: String, included: List<String>): List<String>? {
        val specs = LOGIC.map { inBuild(build, it) } + included.filter { !it.startsWith('/') }
        val listed = counted(root, listOf("ls-files", "--cached", "--others", "--exclude-standard", "-z", "--") + specs) ?: return null
        val trees = listOf(inBuild(build, BUILD_SOURCES)) + included.filter { !it.startsWith('/') }
        return listed
            .split(NUL)
            .filter { it.isNotEmpty() && !aside(root, it, trees) && root.resolve(it).isRegularFile() }
            .distinct()
            .sorted()
    }

    private fun aside(root: Path, file: String, trees: List<String>): Boolean {
        val tree = trees.firstOrNull { file.startsWith("$it/") } ?: return false
        val below = file.removePrefix("$tree/").split('/').dropLast(1)
        return below.indices.any { passedOver(root.resolve(tree).resolve(below.take(it + 1).joinToString("/"))) }
    }

    private fun listed(worktree: Worktree, build: String, included: List<String>): List<String>? {
        val listing = Listing(worktree, watched[worktree]?.looks?.get() ?: 0, build, included)
        val files = listings.get(listing) { logicFiles(worktree.root, build, included) }
        if (files == null) {
            listings.forget(listing)
        }
        return files
    }

    private fun request(worktree: Worktree, build: String, relPath: String, reason: String, retry: Boolean = false) {
        val key = key(worktree, build)
        val module = worktree.moduleOf(relPath)
        val found = find(worktree, build)
        if (reason == NO_MODEL && found.exact != null) {
            return
        }
        val asked = asked(worktree, found, build, module)
        val line = lines.computeIfAbsent(key) { Line() }
        val running = synchronized(line) { line.running }
        val stops = running != null && changed(running, worktree.root, found, asked, build, module)
        synchronized(line) {
            if (line.running != null) {
                if (line.running === running && stops) {
                    line.follow = relPath
                    if (running.stop.complete(Unit)) {
                        quietly { log("sync of ${worktree.root} ${shown(build)} is stopped: $reason") }
                    }
                } else if (line.follow == null) {
                    line.follow = relPath
                }
                return
            }
            if (line.waiting) {
                line.wanted.putIfAbsent(module.orEmpty(), relPath)
                return
            }
            val now = clock()
            val last = attempts[key]
            val left = left(worktree, build, module, asked)?.takeIf { reason in it.reasons }
            if (left != null) {
                if (rested.put(key, left.at) != left.at) {
                    quietly { log("sync of ${worktree.root} ${shown(build)} is not asked for again: $reason, ${left(left)}") }
                }
                return
            }
            val until = last?.takeIf { it.failed }?.let { it.ended.plus(it.rest()) }
            val covered = last != null && covers(last, asked, worktree.root, build, module)
            if (last != null && until != null && covered && !retry && now < until) {
                if (rested.put(key, last.at) != last.at) {
                    val at = last.at.truncatedTo(ChronoUnit.SECONDS)
                    val same =
                        if (last.asked == asked) {
                            "what a sync reads for it is as it was for the sync asked for at $at, which failed"
                        } else {
                            "the sync asked for at $at failed with the same build logic, since when no build script of " +
                                "${module ?: "the root project"} and no settings script of the build was changed"
                        }
                    quietly {
                        log(
                            "sync of ${worktree.root} ${shown(build)} is not asked for before ${until.truncatedTo(ChronoUnit.SECONDS)}: " +
                                "$reason, and $same"
                        )
                    }
                }
                return
            }
            line.waiting = true
            line.wanted[module.orEmpty()] = relPath
            line.before = last
            attempts[key] = last?.running(now, asked) ?: Attempt(now, running = true, failed = false, asked, null, 0, now)
            finishing.computeIfAbsent(key) { CompletableFuture() }
            line.ask = reason to now
        }
        quietly {
            val held = held(key, synchronized(queue) { queue.toList() })
            log("sync of ${worktree.root} ${shown(build)} asked for: $reason${held?.let { "; it $it" }.orEmpty()}")
        }
        toward(worktree, build, relPath) { begin(worktree, build, relPath, synchronized(line) { line.turn }) }
    }

    private fun begin(worktree: Worktree, build: String, relPath: String, turn: Int) {
        val key = key(worktree, build)
        val line = lines.getValue(key)
        val start = { toward(worktree, build, relPath) { enqueue(key) { run(worktree, build, relPath, followUp = false) } } }
        synchronized(line) {
            if (line.turn != turn || !line.waiting) {
                return
            }
            val wait = if (line.hurried) Duration.ZERO else unsettled(worktree, build, line)
            if (wait > Duration.ZERO) {
                line.held = start
                val later = { toward(worktree, build, relPath) { begin(worktree, build, relPath, turn) } }
                val _ = expiry.schedule(syncing, later, wait.toMillis(), TimeUnit.MILLISECONDS)
                return
            }
            line.held = null
            line.turn++
        }
        start()
    }

    private fun begun(key: String, progress: Progress) {
        if (progress.queued) {
            progress.queued = false
            synchronized(queue) { queue -= key }
        }
    }

    private fun enqueue(key: String, sync: () -> Unit) {
        synchronized(queue) {
            syncing.execute(sync)
            queue += key
        }
    }

    private fun toward(worktree: Worktree, build: String, relPath: String, step: () -> Unit) {
        guarded(worktree, build, relPath, followUp = false, queued = false) {
            step()
            ""
        }
    }

    private fun hurry(key: String) {
        val line = lines[key] ?: return
        val start =
            synchronized(line) {
                if (!line.waiting) {
                    return
                }
                line.hurried = true
                val held = line.held ?: return
                line.held = null
                line.turn++
                held
            }
        start()
    }

    private fun unsettled(worktree: Worktree, build: String, line: Line): Duration {
        val now = clock()
        val asked = line.ask?.second ?: now
        if (quiet.isZero || Duration.between(asked, now) >= quiet.multipliedBy(QUIET_LIMIT)) {
            return Duration.ZERO
        }
        val files =
            find(worktree, build).files.orEmpty() +
                catalogs(build) +
                line.wanted.keys.flatMap { own(build, it.ifEmpty { null }) } +
                listOfNotNull(line.moved)
        val unwritten = files.mapNotNull { unwritten(worktree.root.resolve(it), now) }.minOrNull() ?: return Duration.ZERO
        return quiet.minus(unwritten).coerceIn(Duration.ZERO, quiet)
    }

    private fun unwritten(file: Path, now: Instant): Duration? =
        disk.unchanged(file) ?: file.toFile().lastModified().takeIf { it > 0 }?.let { Duration.between(Instant.ofEpochMilli(it), now) }

    private fun waiting(key: String): List<String>? =
        synchronized(queue) { if (key in queue) queue.takeWhile { it != key } else null }

    private fun held(key: String, ahead: List<String>): String? {
        val running =
            lines.entries.firstNotNullOfOrNull { (other, line) ->
                synchronized(line) { line.running }?.takeIf { other != key }?.let { other to it }
            }
        val first = running?.first ?: ahead.firstOrNull() ?: return null
        val named = "the sync of ${first.substringBeforeLast('|')} ${shown(first.substringAfterLast('|'))}"
        val state =
            running
                ?.let { (other, sync) ->
                    val usual = took[other]?.let { " and took ${it.toSeconds()} s the last time" }.orEmpty()
                    ", which has run for ${Duration.between(sync.started, clock()).toSeconds()} s$usual"
                }
                .orEmpty()
        val more = ahead.size - if (running == null) 1 else 0
        val others = if (more > 0) ", and after $more more asked for before it" else ""
        return "begins after $named$state$others"
    }

    private class Progress(
        var asked: Asked? = null,
        var running: Running? = null,
        var prior: Attempt? = null,
        var passed: String? = null,
        var ask: Pair<String, Instant>? = null,
        var logged: Boolean = false,
        var queued: Boolean = false,
    )

    private fun run(worktree: Worktree, build: String, relPath: String?, followUp: Boolean): String =
        guarded(worktree, build, relPath, followUp, queued = true) { progress -> synced(worktree, build, relPath, followUp, progress) }

    private fun guarded(
        worktree: Worktree,
        build: String,
        relPath: String?,
        followUp: Boolean,
        queued: Boolean,
        sync: (Progress) -> String
    ): String {
        val progress = Progress(queued = queued)
        return try {
            sync(progress)
        } catch (failure: Exception) {
            settled(worktree, build, relPath, followUp, progress, failure)
        } catch (failure: Error) {
            settled(worktree, build, relPath, followUp, progress, failure)
            throw failure
        }
    }

    private fun settled(worktree: Worktree, build: String, relPath: String?, followUp: Boolean, progress: Progress, failure: Throwable): String =
        try {
            broken(worktree, build, relPath, followUp, progress, failure)
        } catch (unsettled: Throwable) {
            dropped(worktree, build, relPath, followUp, progress, failure, unsettled)
        }

    /**
     * Avoid reading the clock or requesting more work here. Either can repeat the failure that interrupted cleanup and leave
     * waiters blocked.
     */
    private fun dropped(
        worktree: Worktree,
        build: String,
        relPath: String?,
        followUp: Boolean,
        progress: Progress,
        failure: Throwable,
        unsettled: Throwable
    ): String {
        val key = key(worktree, build)
        val running = progress.running
        val waited = relPath != null || followUp
        lines[key]?.let { line ->
            synchronized(line) {
                if (running == null && waited) {
                    progress.ask = progress.ask ?: line.ask
                    line.ask = null
                    line.waiting = false
                    line.wanted.clear()
                    line.hurried = false
                    line.held = null
                }
                begun(key, progress)
                if (running != null && line.running === running) {
                    line.running = null
                }
                line.follow = null
                if (!line.waiting) {
                    attempts[key]?.takeIf { it.running }?.let { attempts[key] = it.broken("$failure") }
                    finishing.remove(key)?.complete(Unit)
                }
            }
        }
        lost(worktree, build, relPath, progress, failure, null)
        val summary = "${shown(build)}: broke off: $failure, and what is kept of it could not be settled: $unsettled"
        quietly { log("sync of ${worktree.root} $summary") }
        return "$summary\n"
    }

    private fun broken(worktree: Worktree, build: String, relPath: String?, followUp: Boolean, progress: Progress, failure: Throwable): String {
        val key = key(worktree, build)
        val line = lines.computeIfAbsent(key) { Line() }
        val running = progress.running
        val now = clock()
        val attempt =
            synchronized(line) {
                val waited = relPath != null || followUp
                if (running == null && waited) {
                    progress.ask = progress.ask ?: line.ask
                    line.ask = null
                    progress.passed = line.wanted.values.firstOrNull().takeIf { followUp }
                    line.waiting = false
                    line.wanted.clear()
                    line.hurried = false
                    line.held = null
                }
                begun(key, progress)
                if (running != null && line.running === running) {
                    line.running = null
                }
                val prior = progress.prior ?: attempts[key]
                val asked = progress.asked ?: prior?.asked?.takeIf { followUp } ?: Asked(null, "")
                val failures = (prior?.failuresFor(asked) ?: 0) + 1
                line.follow = line.follow ?: progress.passed
                Attempt(
                    running?.started ?: now,
                    running = false,
                    failed = true,
                    asked,
                    failure.toString(),
                    failures,
                    now,
                    running?.seen.orEmpty()
                )
            }
        val settled = runCatching { retrying(worktree, build, relPath, attempt) }.getOrDefault(attempt)
        quietly { followed(worktree, build, line, settled, settled) }
        quietly { views.changed() }
        lost(worktree, build, relPath, progress, failure, now)
        val summary = "${shown(build)}: broke off: $failure"
        quietly { log("sync of ${worktree.root} $summary") }
        return "$summary\n"
    }

    private fun lost(worktree: Worktree, build: String, relPath: String?, progress: Progress, failure: Throwable, ended: Instant?) {
        if (progress.logged) {
            return
        }
        progress.logged = true
        val ask = progress.ask
        val started = progress.running?.started ?: ended
        val asked = ask?.second ?: started
        quietly {
            synced(
                SyncEntry(
                    asked = asked?.toString().orEmpty(),
                    started = started?.toString().orEmpty(),
                    queueSeconds = if (asked != null && started != null) Duration.between(asked, started).toMillis() / MILLIS else 0.0,
                    checkout = worktree.root.toString(),
                    build = shown(build),
                    trigger = ask?.first ?: COMMANDED,
                    triggerPath = relPath,
                    outcome = FAILED_OUTCOME,
                    failure = failure.toString().lineSequence().first().take(FAILURE_NOTED),
                    seconds = if (started != null && ended != null) Duration.between(started, ended).toMillis() / MILLIS else 0.0,
                    routed = progress.running?.let { runCatching { runner.report(worktree.root.resolve(build)) }.getOrNull() },
                )
            )
        }
    }

    private fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun synced(worktree: Worktree, build: String, relPath: String?, followUp: Boolean, progress: Progress): String {
        val root = worktree.root
        val key = key(worktree, build)
        val line = lines.computeIfAbsent(key) { Line() }
        val found = find(worktree, build)
        val module = relPath?.let(worktree::moduleOf)
        val asked = relPath?.let { asked(worktree, found, build, module) } ?: attempts[key]?.asked?.takeIf { followUp } ?: Asked(null, "")
        progress.asked = asked
        val started = clock()
        val running = Running(started, found.files.orEmpty())
        if (relPath != null) {
            val wanted = synchronized(line) { line.wanted.toMap() }
            if (wanted.values.none { file -> due(worktree, file).any { it.first == build } }) {
                return unneeded(worktree, build, relPath, started, progress)
            }
            running.own[module.orEmpty()] = asked.own
            wanted.keys.forEach { running.own.putIfAbsent(it, asked(worktree, found, build, it.ifEmpty { null }).own) }
        }
        note(root, build, running)
        running.properties = properties(root, found.model?.latest().orEmpty().map { it.dir })
        val prior =
            synchronized(line) {
                if (relPath != null || followUp) {
                    progress.ask = line.ask
                    line.ask = null
                    line.moved = null
                    progress.passed = line.wanted.values.firstOrNull().takeIf { followUp }
                    line.waiting = false
                    line.wanted.clear()
                    line.hurried = false
                }
                begun(key, progress)
                line.running = running
                progress.running = running
                val last = attempts[key]
                progress.prior = last
                attempts[key] = last?.running(started, asked) ?: Attempt(started, running = true, failed = false, asked, null, 0, started)
                last
            }
        val before = prior?.saidFor(asked)
        var failed = true
        var said = before
        val out = home.scratch.resolve("$SYNC_OUTPUT/${sha256(key).take(NAME_LENGTH)}")
        val result =
            try {
                watch(worktree, build, relPath, line, running)
                out.deleteRecursively()
                out.createDirectories()
                val offline = gradle(root, build, out, offline = true, running.stop)
                val ran =
                    if (offline.exit != 0 && OFFLINE in offline.output && !running.stop.isDone && !followUp) {
                        gradle(root, build, out, offline = false, running.stop)
                    } else {
                        offline
                    }
                if (running.stop.isDone) {
                    null
                } else if (ran.exit == 0) {
                    said = null
                    ingest(worktree, build, out, started, running).also { failed = false }
                } else {
                    said = wentWrong(ran.output) ?: before
                    "Gradle exit ${ran.exit}, see ${home.logs.resolve(SYNC_LOG)}"
                }
            } catch (failure: Exception) {
                "failed: $failure"
            } finally {
                running.done.complete(Unit)
                try {
                    out.deleteRecursively()
                } catch (_: IOException) {
                }
            }
        val ended = clock()
        if (!failed) {
            took[key] = Duration.between(started, ended)
        }
        if (result == null) {
            runner.interrupted(root.resolve(build), rewritten(root, build, found, running))
        }
        views.changed()
        val stored = !failed && result != null && relPath != null
        val reason = relPath?.takeIf { stored }?.let { file -> due(worktree, file).firstOrNull { it.first == build }?.second }
        val otherwise = reason != null && runner.unsatisfied(root.resolve(build))
        if (reason != null) {
            log("sync of $root ${shown(build)} stored a model that still gives $relPath a reason to sync: $reason")
        }
        val told =
            result ?: if (running.stop.isDone) {
                "a build file changed, so the sync was stopped and nothing was stored"
            } else {
                "a build file changed during the sync, so nothing was stored"
            }
        val by = runner.last(root.resolve(build))?.let { ", by $it" }.orEmpty()
        val summary = "${shown(build)}: $told in ${Duration.between(started, ended).toSeconds()} s$by"
        log("sync of $root $summary")
        tally()?.let { log("before the sync of $root ${shown(build)}, $it") }
        renew(worktree)
        val behind = stored && behindhand[key] == 1
        val again = behind || otherwise
        if (relPath != null && stored && !again) {
            stand(worktree, build, relPath, asked, prior?.takeIf { it.running }?.at ?: started)
        }
        val ask = progress.ask
        val outcome =
            when {
                result != null && !failed -> STORED
                result != null -> FAILED_OUTCOME
                running.stop.isDone -> STOPPED
                else -> CHANGED
            }
        synced(
            SyncEntry(
                asked = (ask?.second ?: started).toString(),
                started = started.toString(),
                queueSeconds = Duration.between(ask?.second ?: started, started).toMillis() / MILLIS,
                checkout = root.toString(),
                build = shown(build),
                trigger = ask?.first ?: COMMANDED,
                triggerPath = relPath,
                outcome = outcome,
                failure = if (outcome == FAILED_OUTCOME) (said ?: result)?.lineSequence()?.first()?.take(FAILURE_NOTED) else null,
                seconds = Duration.between(started, ended).toMillis() / MILLIS,
                routed = runner.report(root.resolve(build)),
            )
        )
        progress.logged = true
        val failures = if (failed) (prior?.failuresFor(asked) ?: 0) + 1 else 0
        val ending =
            if (followUp && failed && prior != null) {
                Attempt(prior.at, running = false, prior.failed, prior.asked, prior.said, prior.failures, prior.ended, prior.seen, prior.retried)
            } else {
                Attempt(started, running = false, failed = failed, asked, said, failures, ended, running.seen.takeIf { failed }.orEmpty())
            }
        val attempt = if (result != null) retrying(worktree, build, relPath, ending) else ending
        if (again) {
            val why = if (behind) BEHIND_ANSWER else "the model it stored still gives $relPath a reason to sync$ANOTHER_WAY"
            log("sync of $root ${shown(build)} is run again at once, this once: $why")
            synchronized(line) { line.follow = line.follow ?: relPath }
        }
        progress.passed?.let { synchronized(line) { line.follow = line.follow ?: it } }
        end(worktree, build, result != null || followUp, attempt, !followUp && !failed && result != null && key in unreadOnline)
        return "$summary\n"
    }

    private fun watch(worktree: Worktree, build: String, relPath: String?, line: Line, running: Running) {
        if (quiet.isZero) {
            return
        }
        val ended = CompletableFuture.anyOf(running.done, running.stop)
        Thread.ofVirtual().name("sync watch").start {
            var moved: String? = null
            while (moved == null && !ended.isDone) {
                try {
                    ended.get(quiet.toMillis(), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    moved = runCatching { moved(worktree.root, build, running) }.getOrNull()
                }
            }
            if (moved != null) {
                synchronized(line) {
                    if (line.running === running && running.stop.complete(Unit)) {
                        line.follow = line.follow ?: relPath
                        line.moved = moved
                        quietly {
                            log(
                                "sync of ${worktree.root} ${shown(build)} is stopped: $moved was changed while it ran: " +
                                    how(worktree.root, moved, running)
                            )
                        }
                    }
                }
            }
        }
    }

    private fun moved(root: Path, build: String, running: Running): String? {
        val read =
            running.seen.keys + running.recent.keys + running.before + catalogs(build) +
                running.own.keys.flatMap { own(build, it.ifEmpty { null }) }
        return read.firstOrNull { altered(root, it, running) }
    }

    private fun unneeded(worktree: Worktree, build: String, relPath: String, at: Instant, progress: Progress): String {
        val key = key(worktree, build)
        val line = lines.getValue(key)
        synchronized(line) {
            progress.ask = line.ask
            line.ask = null
            line.waiting = false
            begun(key, progress)
            line.wanted.clear()
            line.hurried = false
            val before = line.before
            if (before == null) {
                attempts.remove(key)
            } else {
                attempts[key] = before
            }
            finishing.remove(key)?.complete(Unit)
        }
        val ask = progress.ask
        val summary = "${shown(build)}: not run, since nothing it was asked for needs it any more"
        log("sync of ${worktree.root} $summary")
        synced(
            SyncEntry(
                asked = (ask?.second ?: at).toString(),
                started = at.toString(),
                queueSeconds = Duration.between(ask?.second ?: at, at).toMillis() / MILLIS,
                checkout = worktree.root.toString(),
                build = shown(build),
                trigger = ask?.first,
                triggerPath = relPath,
                outcome = UNNEEDED,
            )
        )
        progress.logged = true
        return "$summary\n"
    }

    private fun retrying(worktree: Worktree, build: String, relPath: String?, attempt: Attempt): Attempt {
        if (relPath == null || !attempt.due) {
            return attempt
        }
        val retry = expiry.schedule(syncing, { again(worktree, build, relPath) }, attempt.rest().toMillis(), TimeUnit.MILLISECONDS)
        retries.put(key(worktree, build), retry)?.cancel(false)
        return attempt.retried()
    }

    private fun again(worktree: Worktree, build: String, relPath: String) {
        due(worktree, relPath).firstOrNull {
            it.first == build
        }?.let { (_, reason) -> request(worktree, build, relPath, reason, retry = true) }
    }

    private fun end(worktree: Worktree, build: String, kept: Boolean, attempt: Attempt, unread: Boolean) {
        val line = lines.getValue(key(worktree, build))
        synchronized(line) { line.running = null }
        followed(worktree, build, line, attempt.takeIf { kept }, attempt, unread)
    }

    private fun followed(worktree: Worktree, build: String, line: Line, kept: Attempt?, ended: Attempt, unread: Boolean = false) {
        val key = key(worktree, build)
        val under = kept?.under() ?: Attempt(ended.at, running = true, failed = false, Asked(null, ""), null, 0, ended.at)
        val follow =
            synchronized(line) {
                val follow = line.follow.takeIf { !line.waiting }
                line.follow = null
                when {
                    line.waiting -> attempts[key] = ended.under()
                    follow != null -> attempts[key] = under
                    unread -> trailed(worktree, build, line, under)
                    else -> settle(key, kept)
                }
                follow
            } ?: return
        try {
            due(worktree, follow).firstOrNull { it.first == build }?.let { (_, reason) -> request(worktree, build, follow, reason) }
        } finally {
            synchronized(line) {
                if (!line.waiting) {
                    if (unread) {
                        trailed(worktree, build, line, under)
                    } else {
                        settle(key, kept)
                    }
                }
            }
        }
    }

    /**
     * Hold the lock on [line] until the follow-up sync is queued so other requests see the pending state and the queue
     * change together.
     */
    private fun trailed(worktree: Worktree, build: String, line: Line, under: Attempt) {
        val key = key(worktree, build)
        line.waiting = true
        attempts[key] = under
        finishing.computeIfAbsent(key) { CompletableFuture() }
        line.ask = FOLLOW_UP to under.ended
        quietly { log("sync of ${worktree.root} ${shown(build)} is followed by one without the network: $FOLLOW_UP") }
        enqueue(key) { run(worktree, build, null, followUp = true) }
    }

    private fun settle(key: String, kept: Attempt?) {
        if (kept == null) {
            attempts.remove(key)
        } else {
            attempts[key] = kept
        }
        finishing.remove(key)?.complete(Unit)
    }

    private fun gradle(root: Path, build: String, out: Path, offline: Boolean, stop: CompletableFuture<Unit>): Ran {
        val output = out.resolveSibling("${out.name}.log")
        val heading = "${clock()} $root ${shown(build)}${if (offline) " offline" else ""}\n"
        val command =
            listOf(root.resolve(WRAPPER).toString(), "-p", root.resolve(build).toString()) +
                syncArguments(home.syncScript, home.syncJars(), out, root) +
                listOf("--no-scan", "--no-build-cache", "--console=plain", "-q") +
                listOfNotNull("--offline".takeIf { offline })
        val exit = runner.run(command, root, output, SYNC_LIMIT, stop)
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

    @Suppress("NoRawJson")
    private fun ingest(worktree: Worktree, build: String, out: Path, started: Instant, running: Running): String? {
        val root = worktree.root
        val before = running.before
        val now = clock()
        val projects =
            out.listDirectoryEntries("*.json").mapNotNull { parseObject(it.readText()) }.map { project ->
                val report = ProjectReport.of(project)
                val held = report.script?.let { disk.identity(listOf(root.resolve(it))) }
                JsonObject(
                    project +
                        mapOf(
                            "scriptHash" to JsonPrimitive(report.read ?: held ?: NO_SCRIPT),
                            "synced" to JsonPrimitive(now.toEpochMilli()),
                            "began" to JsonPrimitive(started.toEpochMilli())
                        )
                )
            }
        check(projects.isNotEmpty()) { "Gradle reported no projects" }
        val reported = projects.map(ProjectReport::of)
        val shared =
            runCatching { out.resolve(SHARED).listDirectoryEntries() }.getOrDefault(emptyList()).associate { section ->
                section.name to
                    runCatching { section.listDirectoryEntries("*.json") }
                        .getOrDefault(emptyList())
                        .mapNotNull { held -> parseObject(held.readText())?.let { held.name.removeSuffix(".json") to it } }
                        .toMap()
            }
        val follows = follows(root, build, reported, shared)
        val included = reported.firstOrNull { it.path == ":" }?.included.orEmpty()
        val files = checkNotNull(logicFiles(root, build, included)) { "git could not list the build logic" }
        val read = files + reported.mapNotNull { it.script } + catalogs(build)
        val gone = before.firstOrNull { it !in files }
        val noted = running.seen.keys + running.recent.keys
        val later = read.firstOrNull { it !in noted && root.resolve(it).toFile().lastModified() > started.toEpochMilli() }
        if (gone != null) {
            log("sync of $root ${shown(build)} began at $started and stores nothing: $gone is no longer among the build logic")
            return null
        }
        if (later != null) {
            val written = Instant.ofEpochMilli(root.resolve(later).toFile().lastModified())
            log("sync of $root ${shown(build)} began at $started and stores nothing: $later was written at $written")
            return null
        }
        val moved = read.firstOrNull { it in noted && altered(root, it, running) }
        if (moved != null) {
            log(
                "sync of $root ${shown(build)} began at $started and stores nothing: " +
                    "$moved was changed since, by what the file system says of it or by what it holds"
            )
            return null
        }
        if (reported.any { UNREAD_ONLINE in it.unread.values }) {
            unreadOnline.add(key(worktree, build))
        } else {
            unreadOnline.remove(key(worktree, build))
        }
        if (behind(root, build, reported, started)) {
            behindhand.merge(key(worktree, build), 1, Int::plus)
        } else {
            behindhand.remove(key(worktree, build))
        }
        val logic = logic(root, files, follows, afresh = true)
        val directory = store(worktree.repo.main, build).createDirectories()
        val file = directory.resolve("$logic.json")
        val fresh = reported.mapTo(mutableSetOf()) { it.dir to it.scriptHash }
        val stored = file.takeIf { it.exists() }?.let { current(StoredModel.read(it.readText())) }
        val earlier =
            stored
                ?.projects
                .orEmpty()
                .map { it to ProjectReport.of(it) }
                .filter { (_, report) -> Pair(report.dir, report.scriptHash) !in fresh }
                .groupBy { (_, report) -> report.dir }
                .values
                .flatMap { variants -> variants.sortedByDescending { (_, report) -> report.synced }.take(VARIANTS_KEPT - 1) }
        val kept = projects.zip(reported) + earlier
        val merged =
            (stored?.shared?.keys.orEmpty() + shared.keys).associateWith { section ->
                val parsers = roster.parsers.filter { it.id == section }
                val named = parsers.flatMap { parser -> kept.flatMap { (_, report) -> names(parser, report) } }.toSet()
                val entries = stored?.shared?.get(section).orEmpty() + shared[section].orEmpty()
                if (parsers.isEmpty()) entries else entries.filterKeys { it in named }
            }
        val model =
            StoredModel(
                MODEL_FORMAT,
                follows.map { StoredFollow(it.tool, it.version, it.catalog, it.key) },
                merged,
                kept.map { (project, _) -> project }
            )
        val written = directory.resolve("$logic.json.part")
        written.writeText(model.text())
        Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        disk.changed(file)
        directory
            .listDirectoryEntries("*.json")
            .filter {
                it != file && Duration.between(Files.getLastModifiedTime(it).toInstant(), now) > MODELS_KEPT
            }
            .forEach { old -> listOf(old, old.resolveSibling(old.name.removeSuffix(JSON) + STANDING)).forEach(Path::deleteIfExists) }
        return "${reported.size} projects"
    }

    private fun names(parser: SectionParser, project: ProjectReport): List<String> =
        project.sections[parser.id]?.let { section -> runCatching { parser.names(section) }.getOrNull() }.orEmpty()

    private fun follows(root: Path, build: String, projects: List<ProjectReport>, shared: Map<String, Map<String, JsonObject>>): List<Follow> {
        val reader = WiringReader(roster.parsers)
        val held = reader.shared(shared).mapValues { it.value.values }
        val reported = Reported(projects.map { reader.project(build, it) }, held)
        val versions = roster.analyzers.flatMapTo(mutableSetOf()) { it.tooling.versions(reported) }
        val catalogs =
            catalogs(build)
                .filter { root.resolve(it).exists() }
                .map { catalog -> Toml.parse(root.resolve(catalog)).let { Triple(catalog, catalogVersions(it), catalogReferences(it)) } }
        return versions
            .mapNotNull { (tool, groups, version) ->
                catalogs.firstNotNullOfOrNull { (catalog, pinned, references) ->
                    val keys = references.filterKeys { it in groups }.values.flatten().distinct().filter { pinned[it] == version }
                    keys.singleOrNull()?.let { Follow(tool, version, catalog, it) }
                }
            }
            .distinctBy { listOf(it.tool, it.version, it.catalog, it.key) }
    }

    private fun catalogs(build: String): List<String> =
        listOf(inBuild(build, CATALOG), CATALOG).distinct()

    private fun shown(build: String): String =
        build.ifEmpty { "." }

    private fun store(main: Path, build: String): Path =
        home.sync
            .resolve(
                "${main.name}-${sha256(main.toString()).take(REPO_HASH_LENGTH)}"
            )
            .resolve(if (build.isEmpty()) ROOT_BUILD else build.replace('/', '+'))
}

private const val JSON = ".json"

private const val STANDING = ".standing"

private const val UNLISTED = "git gave no answer about which Gradle builds"

internal fun syncArguments(script: Path, logic: List<Path>, out: Path, root: Path): List<String> =
    listOf(
        "-I",
        script.toString(),
        TASK,
        "-Dentangler.classpath=${logic.joinToString(File.pathSeparator)}",
        "-Dentangler.out=$out",
        "-Dentangler.root=$root",
        "-Dentangler.stamp=${(listOf(script) + logic).joinToString("") { if (it.exists()) sha256(it) else "" }}"
    )

internal fun interface SyncRunner {
    fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int

    fun routes(): List<String> =
        emptyList()

    fun last(build: Path): String? =
        null

    fun unsatisfied(build: Path): Boolean =
        false

    fun interrupted(build: Path, rewritten: Set<String>?) {
    }

    fun report(build: Path): Routed? =
        null
}

internal object GradleProcess : SyncRunner {
    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        val builder =
            ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        builder.environment().putIfAbsent("JAVA_HOME", System.getProperty("java.home"))
        val process = builder.start()
        try {
            CompletableFuture.anyOf(process.onExit(), stop).get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
        }
        if (!process.isAlive) {
            return process.exitValue()
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly)
        process.destroyForcibly().waitFor()
        return TIMED_OUT
    }
}

internal const val WRAPPER = "gradlew"

private const val COMMANDED = "the sync command asked for it"

private const val FOLLOW_UP = "a sync with the network left compile classpaths unread"
private const val SOONER = ", or sooner when a build script changes"
private const val BEHIND_ANSWER = "Gradle answered from before a build script changed"
private const val ANOTHER_WAY = ", and it is synced another way next"
private const val STORED = "stored"
private const val STOPPED = "stopped"
private const val CHANGED = "changed"
private const val UNNEEDED = "unneeded"
private const val MODULE_PROPERTIES = "gradle.properties"

private const val QUIET_LIMIT = 5L
private const val FAILED_OUTCOME = "failed"
private const val FAILURE_NOTED = 300
private const val SHOWN_HASH = 12
private const val MILLIS = 1000.0
private const val TASK = "entanglerModel"

internal const val CATALOG = "gradle/libs.versions.toml"
private const val SYNC_LOG = "sync.log"
private const val SYNC_OUTPUT = "sync"

private const val ROOT_BUILD = "root"
private val LOGIC = BUILD_SCRIPTS + SETTINGS + listOf("gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc")

private val INCLUDE = Regex("""^\s*include[\s(]""")
private const val NAME_LENGTH = 16
private const val REPO_HASH_LENGTH = 8

private const val MODEL_CHARACTERS_KEPT = 64L * 1024 * 1024
private const val VARIANTS_KEPT = 3
private const val PLUGINS = "gradle"
private const val BUILD_SOURCES = "buildSrc"
private const val OUTPUTS = "build"
private const val MODEL_ENDING = ".json"
private val PLUGIN_ENDINGS = listOf(".gradle", ".gradle.kts", ".toml")
private val LOGIC_NAMES = BUILD_SCRIPTS + SETTINGS + "gradle.properties"
private val FAILED_RESTS = listOf(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(20), Duration.ofHours(1))
private val LOCKED_REST = Duration.ofSeconds(15)

private const val LOCK_TIMEOUT = "Timeout waiting to lock"

internal val MODELS_KEPT: Duration = Duration.ofDays(14)
private val MARK_EVERY = Duration.ofDays(1)
private val SYNC_LIMIT = Duration.ofMinutes(20)
private const val OFFLINE = "offline mode"
private const val WENT_WRONG = "* What went wrong:"
private const val TRY = "* Try:"
private const val FAILURE_LENGTH = 1_200

private const val MODEL_FORMAT = 3
