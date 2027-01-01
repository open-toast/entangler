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

package com.toasttab.entangler.incremental

import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.workspace.Routed
import com.toasttab.entangler.workspace.SyncRunner
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText

/**
 * Gradle 9.9.4 can reuse a stale model, so check it against the build script and the directories under `src`. Task syncs use a separate cache
 * entry, so the next Tooling API request must still bypass a suspect entry. Gradle configures projects in a different order for the Tooling API,
 * so a failure there alone doesn't mean [task] will fail.
 */
internal class IncrementalRunner(
    private val task: SyncRunner,
    private val route: Route,
    private val models: ModelSource,
    private val clock: () -> Instant,
    private val measured: (String, Duration) -> Unit,
    private val blocks: Blocks,
    private val load: () -> Double,
    private val auditEvery: Int,
    private val suspects: Suspects,
    private val log: (String) -> Unit,
) : SyncRunner {
    private class Notes(
        val load: Double,
        val began: Instant,
    ) {
        var block: Block? = null
        var auditTook: Duration? = null
        var drawn = false
        var forced: String? = null
        var gradle: Duration? = null
        var readAgain: Int? = null
        var reused: Int? = null
        var said: String? = null
        var daemon: Long? = null
        var daemonStarted: Long? = null
        var afresh: Boolean? = null
        var named: Int? = null
        var first: Boolean? = null
        var own: Boolean? = null
        var agent: String? = null
        var tooling: String? = null
        var audit: String? = null
        var differs: Map<String, List<String>>? = null
        var reordered: Map<String, List<String>>? = null

        var held = false

        fun routed(how: String): Routed {
            val up = daemonStarted?.let { began.toEpochMilli() - it }
            return Routed(
                route = how,
                drawn = drawn,
                forced = forced,
                block = block?.index,
                blockRoute = block?.let { if (it.tooling) TOOLING_ROUTE else TASK_ROUTE },
                blockSeconds = block?.let { Duration.between(it.began, began).toSeconds() },
                load = load,
                gradleSeconds = gradle?.let { it.toMillis() / MILLIS },
                readAgain = readAgain,
                reused = reused,
                gradleSaid = said,
                daemon = daemon,
                daemonStartedForRequest = up?.let { it < 0 },
                daemonAgeSeconds = up?.takeIf { it >= 0 }?.let { it / MILLIS.toLong() },
                afresh = afresh,
                named = named,
                first = first,
                ownDaemon = own,
                agent = agent,
                tooling = tooling?.takeIf { !it.startsWith(BEHIND) },
                discardedProject = tooling?.takeIf { it.startsWith(BEHIND) }?.removePrefix(BEHIND)?.substringBefore(FROM_BEFORE),
                discardedFact = tooling?.takeIf { it.startsWith(BEHIND) }?.substringAfter(FROM_BEFORE)?.substringBefore(": it lists"),
                audited = audit != null,
                audit = audit,
                auditSeconds = auditTook?.let { it.toMillis() / MILLIS },
                differs = differs,
                reordered = reordered,
            )
        }
    }

    private val notes = ConcurrentHashMap<Path, Notes>()
    private val reports = ConcurrentHashMap<Path, Routed>()
    private val unaudited = ConcurrentHashMap<Path, Int>()
    private val lastStamp = ConcurrentHashMap<Path, Int>()
    private val ran = ConcurrentHashMap<Path, String>()
    private val underWay = ConcurrentHashMap<Path, Pair<String, Instant>>()
    private val behind = ConcurrentHashMap<Path, Int>()
    private val counted = ConcurrentHashMap<Path, String>()

    private val unresolved = ConcurrentHashMap.newKeySet<Path>()

    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        val asked = Asked.of(command) ?: return task.run(command, directory, output, limit, stop)
        val started = clock()
        val noted = Notes(load(), started)
        notes[asked.build] = noted
        var how = TASK_ROUTE
        try {
            val answered =
                try {
                    tooling(asked, output, limit, stop)
                } catch (failure: Throwable) {
                    failed(asked, failure.toString().lineSequence().first())
                }
            how =
                if (answered == Answer.YES || answered == Answer.STOPPED) {
                    TOOLING_ROUTE
                } else if (answered == Answer.NO) {
                    TASK_ROUTE
                } else {
                    FALLBACK_ROUTE
                }
            if (answered == Answer.FAILED) {
                noted.drawn = false
                noted.forced = FELL_BACK
            }
            val exit =
                when (answered) {
                    Answer.YES -> 0

                    Answer.STOPPED -> TIMED_OUT

                    Answer.NO, Answer.FAILED -> {
                        underWay[asked.build] = how to started
                        val began = clock()
                        task.run(command, directory, output, limit, stop).also {
                            noted.gradle = Duration.between(began, clock())
                            daemon(asked.out, noted)
                            if (noted.held && it != 0 && it != TIMED_OUT && !stop.isDone) {
                                route.acquitted(asked.build)
                                log(
                                    "sync of ${asked.build} failed by the task as well, so its failure through the Tooling API is held " +
                                        "against that route only until a sync by the task goes through"
                                )
                            }
                        }
                    }
                }
            if (answered != Answer.YES && exit == 0) {
                route.learn(asked.build, asked.out, how, byTask = true)
            }
            if (answered == Answer.YES && route.drawing && due(asked.build)) {
                audit(asked, command, directory, output, limit, stop, noted)
            }
            if (answered == Answer.STOPPED) {
                ran[asked.build] = TOOLING_ROUTE
            } else {
                ran[asked.build] = if (answered == Answer.YES) "$how, ${counted[asked.build]}" else how
                measured("sync µs|$how", Duration.between(started, clock()))
            }
            return exit
        } finally {
            underWay.remove(asked.build)
            notes.remove(asked.build)
            reports[asked.build] = noted.routed(how)
        }
    }

    override fun report(build: Path): Routed? =
        reports.remove(build)

    private fun due(build: Path): Boolean =
        (unaudited.merge(build, 1) { before, one -> before + one } ?: 0) >= auditEvery

    @OptIn(ExperimentalPathApi::class)
    private fun audit(
        asked: Asked,
        command: List<String>,
        directory: Path,
        output: Path,
        limit: Duration,
        stop: CompletableFuture<Unit>,
        noted: Notes,
    ) {
        val tooling = held(asked.out)
        asked.out.deleteRecursively()
        asked.out.createDirectories()
        val began = clock()
        underWay[asked.build] = "$TASK_ROUTE, to compare with $TOOLING_ROUTE" to began
        val exit = runCatching { task.run(command, directory, output, limit, stop) }.getOrDefault(TIMED_OUT)
        noted.auditTook = Duration.between(began, clock())
        val compared = if (exit == 0 && !stop.isDone) differences(tooling, held(asked.out)) else null
        if (exit != 0 || stop.isDone) {
            asked.out.deleteRecursively()
            tooling.forEach { (file, text) -> asked.out.resolve(file).also { it.parent.createDirectories() }.writeText(text) }
        } else {
            route.learn(asked.build, asked.out, TOOLING_ROUTE, byTask = true)
        }
        noted.audit =
            when {
                compared == null -> INCONCLUSIVE
                compared.none -> IDENTICAL
                compared.content.isEmpty() -> REORDERED
                else -> DIFFERENT
            }
        if (compared != null) {
            unaudited.remove(asked.build)
            noted.differs = compared.content.ifEmpty { null }
            noted.reordered = compared.order.ifEmpty { null }
            said(asked.build, compared.content, "differs from")
            said(asked.build, compared.order, "is in another order than")
        }
    }

    private fun said(build: Path, found: Map<String, List<String>>, how: String) {
        if (found.isNotEmpty()) {
            val named =
                found.entries.take(DIFFERENCES_LOGGED).joinToString("; ") { (project, facts) ->
                    "$project in ${facts.joinToString(", ")}"
                }
            log("sync of $build through the Tooling API $how the task sync of the same in ${found.size} projects: $named")
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun held(out: Path): Map<String, String> =
        out.walk().filter { it.name.endsWith(REPORT_ENDING) }.associate { it.relativeTo(out).toString() to it.readText() }

    private fun daemon(out: Path, noted: Notes) {
        val said = runCatching { out.resolve(DAEMON_FILE).readText().trim().split(' ') }.getOrNull() ?: return
        noted.daemon = said.firstOrNull()?.toLongOrNull()
        noted.daemonStarted = said.getOrNull(1)?.toLongOrNull()
    }

    override fun routes(): List<String> =
        drawn() +
            route.describe() +
            underWay.entries.sortedBy { it.key }.map { (build, sync) ->
                "sync of $build: under way for ${Duration.between(sync.second, clock()).toSeconds()} s, by ${sync.first}"
            }

    private fun drawn(): List<String> {
        if (!route.drawing) {
            return emptyList()
        }
        val block = blocks.at(clock())
        val way = if (block.tooling) "go through $TOOLING_ROUTE" else "run $TASK_ROUTE"
        return listOf(
            "syncs that begin before ${block.ends} $way where they could do either, as drawn for this ${BLOCK.toMinutes()} min; " +
                "the next drawn the other way begin at ${blocks.turn(block).began}"
        )
    }

    override fun last(build: Path): String? =
        ran[build]

    override fun unsatisfied(build: Path): Boolean {
        if (ran[build]?.startsWith(TOOLING_ROUTE) != true) {
            return false
        }
        suspect(build)
        route.once(build)
        log("sync of $build through the Tooling API left what it was asked for as it was, so the task runs next")
        return true
    }

    /**
     * If a file changes during a Tooling API request, Gradle can cache a model built from the old contents under the key
     * for the new contents.
     */
    override fun interrupted(build: Path, rewritten: Set<String>?) {
        val stopped = unresolved.remove(build)
        if (!stopped && ran[build]?.startsWith(TOOLING_ROUTE) != true) {
            return
        }
        if (rewritten == null) {
            suspect(build)
            log("sync of $build through the Tooling API ran while files it reads were written, so Gradle is asked afresh next")
        } else {
            suspects.doubt(build, rewritten)
            log(
                "sync of $build through the Tooling API ran while build scripts were written, so Gradle is asked to read " +
                    "${rewritten.size} projects again next: ${rewritten.take(PROJECTS_LOGGED).joinToString(", ")}"
            )
        }
        suspects.asking(build, false)
    }

    private fun tooling(asked: Asked, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Answer {
        val noted = notes.getValue(asked.build)
        val block = if (route.drawing) blocks.at(noted.began) else null
        noted.block = block
        val declined = route.declined(asked.build)
        if (declined != null) {
            noted.forced = declined
            return Answer.NO
        }
        if (block?.tooling == false) {
            noted.drawn = true
            return Answer.NO
        }
        if (unresolved.remove(asked.build)) {
            suspect(asked.build)
        }
        val stamp = suspects.of(asked.build)
        val before = lastStamp.put(asked.build, stamp)
        val afresh = before != null && before != stamp
        noted.first = before == null
        noted.agent = route.marker(asked.build)
        noted.afresh = afresh
        noted.named = suspects.doubted(asked.build).size
        noted.drawn = block != null && !afresh
        if (block == null) {
            noted.forced = ALWAYS
        } else if (afresh) {
            noted.forced = ASKED_AFRESH
        }
        val own = !route.shared(asked.build)
        noted.own = own
        val daemon = if (own) OWN_DAEMON else SHARED_DAEMONS
        underWay[asked.build] = "$TOOLING_ROUTE on $daemon" to clock()
        log("sync of ${asked.build} is asked of the Tooling API, on $daemon")
        suspects.asking(asked.build, true)
        val failure = fetch(asked, afresh(asked), output, limit, stop, own)
        if (failure == null || !stop.isDone) {
            suspects.asking(asked.build, false)
        }
        noted.tooling = failure?.take(TOOLING_NOTED)
        return when {
            failure == null -> {
                behind.remove(asked.build)
                route.learn(asked.build, asked.out, TOOLING_ROUTE, byTask = false)
                Answer.YES
            }

            stop.isDone -> {
                unresolved.add(asked.build)
                log("sync of ${asked.build} through the Tooling API was stopped")
                Answer.STOPPED
            }

            UNMARKED in failure && !own -> {
                log("the Gradle daemon that answered for ${asked.build} is not marked by this worker's agent, so the task runs")
                Answer.FAILED
            }

            failure.startsWith(BEHIND) && again(asked.build) < BEHIND_LIMIT -> {
                suspect(asked.build)
                log("sync of ${asked.build} through the Tooling API is thrown away, so the task runs this once: $failure")
                Answer.FAILED
            }

            failure.startsWith(CONTRADICTED) -> {
                route.forget(asked.build)
                log("sync of ${asked.build} through the Tooling API is thrown away, so the task runs and says what the build is: $failure")
                Answer.FAILED
            }

            TOOK_LONGER in failure -> {
                route.slow(asked.build, SLOW_BACK_OFF)
                log("sync of ${asked.build} through the Tooling API $failure, so the task runs for ${SLOW_BACK_OFF.toMinutes()} min")
                Answer.FAILED
            }

            else -> failed(asked, failure).also { noted.held = true }
        }
    }

    private fun suspect(build: Path) {
        suspects.raise(build)
    }

    private fun afresh(asked: Asked): List<String> {
        val times = suspects.of(asked.build)
        val named = suspects.doubted(asked.build).toSortedMap().map { (project, often) -> "$AGAIN$project=$often" }
        return asked.arguments.map { if (times > 0 && it.startsWith(STAMP)) "$it+$times" else it } + named
    }

    private fun again(build: Path): Int =
        ((behind[build] ?: 0) + 1).also { behind[build] = it }

    private fun failed(asked: Asked, failure: String): Answer {
        notes[asked.build]?.tooling = failure.take(TOOLING_NOTED)
        route.failed(asked.build, failure)
        log("sync of ${asked.build} through the Tooling API failed, so the task runs: $failure")
        return Answer.FAILED
    }

    private enum class Answer { YES, NO, FAILED, STOPPED }

    @OptIn(ExperimentalPathApi::class)
    private fun fetch(
        asked: Asked,
        arguments: List<String>,
        output: Path,
        limit: Duration,
        stop: CompletableFuture<Unit>,
        own: Boolean,
    ): String? =
        try {
            val started = clock()
            val fetched = models.fetch(asked.build, arguments, output, limit, stop, own)
            val answered = clock()
            val stale = stale(fetched, asked.root, started) ?: route.contradicted(asked.build, fetched["$PROJECT:"])
            if (stale == null) {
                write(fetched, asked.out)
                told(asked.build, fetched, output, started, answered)
            }
            stale
        } catch (failure: Throwable) {
            asked.out.deleteRecursively()
            asked.out.createDirectories()
            causes(failure)
        }

    private fun stale(fetched: Map<String, String>, root: Path, started: Instant): String? =
        fetched.entries.filter { it.key.startsWith(PROJECT) }.firstNotNullOfOrNull { (key, json) ->
            val head = json.take(SCRIPT_WITHIN)
            (scriptChanged(head, root, started) ?: listingChanged(head, root))?.let { "$BEHIND${key.removePrefix(PROJECT)} from before $it" }
        }

    private fun scriptChanged(head: String, root: Path, started: Instant): String? {
        val read = SCRIPT.find(head) ?: return null
        val script = root.resolve(STRINGS.decodeFromString<String>("\"${read.groupValues[1]}\""))
        val changed = sha256(script.readBytes()) != read.groupValues[2] && script.getLastModifiedTime().toInstant() <= started
        return "$script changed".takeIf { changed }
    }

    private fun listingChanged(head: String, root: Path): String? {
        val dir = DIR.find(head) ?: return null
        val sets = SETS.find(head) ?: return null
        val src = root.resolve(STRINGS.decodeFromString<String>("\"${dir.groupValues[1]}\"")).resolve("src")
        val now = src.toFile().list().orEmpty().sorted()
        val listed = STRINGS.decodeFromString<List<String>>(sets.value.substringAfter(':'))
        return "$src changed: it lists $listed and the checkout has $now".takeIf { listed != now }
    }

    private fun told(build: Path, fetched: Map<String, String>, output: Path, started: Instant, answered: Instant) {
        val built = fetched.filterKeys { it.startsWith(BUILT) }.values.map(String::toLong)
        val again = built.count { it >= started.toEpochMilli() }
        val said = runCatching { output.readLines().filter { CACHE in it }.joinToString("; ") }.getOrDefault("")
        counted[build] = "$again of ${built.size} projects read again"
        notes[build]?.let {
            it.gradle = Duration.between(started, answered)
            it.readAgain = again
            it.reused = built.size - again
            it.said = said.ifEmpty { null }
            it.daemon = fetched[DAEMON]?.toLongOrNull()
            it.daemonStarted = fetched[DAEMON_STARTED]?.toLongOrNull()
        }
        val up = fetched[DAEMON_STARTED]?.toLongOrNull()?.let { started.toEpochMilli() - it }
        val age = if (up == null || up < 0) "started for this request" else "up ${Duration.ofMillis(up).toMinutes()} min before it"
        log(
            "sync of $build through the Tooling API: Gradle daemon ${fetched[DAEMON]}, $age, answered in " +
                "${Duration.between(started, answered).toMillis()} ms, having read $again of ${built.size} projects again and " +
                "returned ${built.size - again} from its cache; the models were written in " +
                "${Duration.between(answered, clock()).toMillis()} ms; Gradle said: ${said.ifEmpty { "nothing of its cache" }}"
        )
    }

    private fun write(fetched: Map<String, String>, out: Path) {
        fetched.filterKeys { it.startsWith(PROJECT) || it.startsWith(SHARED) }.forEach { (key, json) ->
            val file =
                if (key.startsWith(PROJECT)) {
                    out.resolve("${key.removePrefix(PROJECT).replace(':', '%')}.json")
                } else {
                    out.resolve("shared/${key.removePrefix(SHARED)}.json")
                }
            file.parent.createDirectories()
            file.writeText(json)
        }
    }

    private fun causes(failure: Throwable): String =
        generateSequence(failure) { it.cause }
            .map { it.toString().lineSequence().first() }
            .distinct()
            .joinToString(": ")
            .take(FAILURE_LENGTH)
}

internal class Asked(
    val build: Path,
    val out: Path,
    val root: Path,
    val arguments: List<String>
) {
    companion object {
        fun of(command: List<String>): Asked? {
            val out = command.firstOrNull { it.startsWith(OUT) }?.removePrefix(OUT)
            val root = command.firstOrNull { it.startsWith(ROOT) }?.removePrefix(ROOT)
            val project = command.indexOf("-p")
            if (out == null || root == null || project < 0 || project + 1 >= command.size || TASK !in command) {
                return null
            }
            val arguments =
                command.filterIndexed { index, argument -> index != 0 && index != project && index != project + 1 && argument != TASK }
            return Asked(Path.of(command[project + 1]), Path.of(out), Path.of(root), arguments)
        }
    }
}

private const val OUT = "-Dentangler.out="
private const val ROOT = "-Dentangler.root="
private const val TASK = "entanglerModel"

private const val STAMP = "-Dentangler.stamp="

private const val AGAIN = "-Dentangler.again."
private const val PROJECTS_LOGGED = 5
private const val FAILURE_LENGTH = 600
private const val TOOLING_NOTED = 300
private const val MILLIS = 1000.0
private const val REPORT_ENDING = ".json"
private const val FROM_BEFORE = " from before "
private const val IDENTICAL = "identical"
private const val DIFFERENT = "different"
private const val REORDERED = "reordered"
private const val INCONCLUSIVE = "inconclusive"
private const val DIFFERENCES_LOGGED = 5
private const val ALWAYS = "the route is on"
private const val ASKED_AFRESH = "Gradle is asked afresh, after a sync through the Tooling API that was thrown away, stopped or changed nothing"
private const val FELL_BACK = "the Tooling API did not answer"

internal const val DAEMON_FILE = "daemon"

private const val CACHE = "onfiguration cache"

private const val BEHIND = "Gradle returned the model of "

private const val BEHIND_LIMIT = 2

private val SLOW_BACK_OFF: Duration = Duration.ofMinutes(30)

internal const val AUDIT_EVERY = 10
private const val OWN_DAEMON = "a Gradle daemon of its own"
private const val SHARED_DAEMONS = "the build's Gradle daemons"

private val SCRIPT = Regex(""""script":"((?:[^"\\]|\\.)*)","read":"([0-9a-f]+)"""")

private val DIR = Regex(""""dir":"((?:[^"\\]|\\.)*)"""")

private val SETS = Regex(""""sets":\[(?:"(?:[^"\\]|\\.)*"(?:,"(?:[^"\\]|\\.)*")*)?]""")
private const val SCRIPT_WITHIN = 4_096
private val STRINGS = kotlinx.serialization.json.Json
