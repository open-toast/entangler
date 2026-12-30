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
import kotlin.io.path.readBytes
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Gradle 9.9.4 can reuse a stale model, so check it against the build script and the directories under `src`.
 */
internal class IncrementalRunner(
    private val task: SyncRunner,
    private val route: Route,
    private val models: ModelSource,
    private val clock: () -> Instant,
    private val measured: (String, Duration) -> Unit,
    private val log: (String) -> Unit,
) : SyncRunner {
    private val ran = ConcurrentHashMap<Path, String>()
    private val underWay = ConcurrentHashMap<Path, Pair<String, Instant>>()
    private val behind = ConcurrentHashMap<Path, Int>()
    private val counted = ConcurrentHashMap<Path, String>()
    private val suspect = ConcurrentHashMap<Path, Int>()

    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        val asked = Asked.of(command) ?: return task.run(command, directory, output, limit, stop)
        val started = clock()
        try {
            val answered =
                try {
                    tooling(asked, output, limit, stop)
                } catch (failure: Throwable) {
                    failed(asked, failure.toString().lineSequence().first())
                }
            val how =
                if (answered == Answer.YES) {
                    TOOLING_ROUTE
                } else if (answered == Answer.NO) {
                    TASK_ROUTE
                } else {
                    FALLBACK_ROUTE
                }
            val exit =
                when (answered) {
                    Answer.YES -> 0

                    Answer.STOPPED -> TIMED_OUT

                    Answer.NO, Answer.FAILED -> {
                        underWay[asked.build] = how to started
                        task.run(command, directory, output, limit, stop)
                    }
                }
            if (answered != Answer.YES && exit == 0) {
                route.learn(asked.build, asked.out, how, byTask = true)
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
        }
    }

    override fun routes(): List<String> =
        route.describe() +
            underWay.entries.sortedBy { it.key }.map { (build, sync) ->
                "sync of $build: under way for ${Duration.between(sync.second, clock()).toSeconds()} s, by ${sync.first}"
            }

    override fun last(build: Path): String? =
        ran[build]

    override fun unsatisfied(build: Path) {
        if (ran[build]?.startsWith(TOOLING_ROUTE) == true) {
            suspect(build)
            route.once(build)
            log("sync of $build through the Tooling API left what it was asked for as it was, so the task runs next")
        }
    }

    private fun tooling(asked: Asked, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Answer {
        if (route.declined(asked.build) != null) {
            return Answer.NO
        }
        val own = !route.shared(asked.build)
        val daemon = if (own) OWN_DAEMON else SHARED_DAEMONS
        underWay[asked.build] = "$TOOLING_ROUTE on $daemon" to clock()
        log("sync of ${asked.build} is asked of the Tooling API, on $daemon")
        val failure = fetch(asked, afresh(asked), output, limit, stop, own)
        return when {
            failure == null -> {
                behind.remove(asked.build)
                route.learn(asked.build, asked.out, TOOLING_ROUTE, byTask = false)
                Answer.YES
            }

            stop.isDone -> {
                suspect(asked.build)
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

            TOOK_LONGER in failure -> {
                route.slow(asked.build, SLOW_BACK_OFF)
                log("sync of ${asked.build} through the Tooling API $failure, so the task runs for ${SLOW_BACK_OFF.toMinutes()} min")
                Answer.FAILED
            }

            else -> failed(asked, failure)
        }
    }

    private fun suspect(build: Path) {
        suspect.merge(build, 1) { before, one -> before + one }
    }

    private fun afresh(asked: Asked): List<String> {
        val times = suspect[asked.build] ?: return asked.arguments
        return asked.arguments.map { if (it.startsWith(STAMP)) "$it+$times" else it }
    }

    private fun again(build: Path): Int =
        ((behind[build] ?: 0) + 1).also { behind[build] = it }

    private fun failed(asked: Asked, failure: String): Answer {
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
            val stale = stale(fetched, asked.root, started)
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
private const val FAILURE_LENGTH = 600

private const val CACHE = "onfiguration cache"

private const val BEHIND = "Gradle returned the model of "

private const val BEHIND_LIMIT = 2

private val SLOW_BACK_OFF: Duration = Duration.ofMinutes(30)
private const val OWN_DAEMON = "a Gradle daemon of its own"
private const val SHARED_DAEMONS = "the build's Gradle daemons"

private val SCRIPT = Regex(""""script":"((?:[^"\\]|\\.)*)","read":"([0-9a-f]+)"""")

private val DIR = Regex(""""dir":"((?:[^"\\]|\\.)*)"""")

private val SETS = Regex(""""sets":\[(?:"(?:[^"\\]|\\.)*"(?:,"(?:[^"\\]|\\.)*")*)?]""")
private const val SCRIPT_WITHIN = 4_096
private val STRINGS = kotlinx.serialization.json.Json
