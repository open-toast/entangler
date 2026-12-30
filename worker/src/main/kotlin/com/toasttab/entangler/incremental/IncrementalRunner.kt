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
import kotlin.io.path.writeText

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
            if (answered != Answer.STOPPED) {
                ran[asked.build] = how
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

    private fun tooling(asked: Asked, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Answer {
        if (route.declined(asked.build) != null) {
            return Answer.NO
        }
        val own = !route.shared(asked.build)
        val daemon = if (own) OWN_DAEMON else SHARED_DAEMONS
        underWay[asked.build] = "$TOOLING_ROUTE on $daemon" to clock()
        log("sync of ${asked.build} is asked of the Tooling API, on $daemon")
        val failure = fetch(asked, output, limit, stop, own)
        return when {
            failure == null -> {
                route.learn(asked.build, asked.out, TOOLING_ROUTE, byTask = false)
                Answer.YES
            }

            stop.isDone -> {
                log("sync of ${asked.build} through the Tooling API was stopped")
                Answer.STOPPED
            }

            UNMARKED in failure && !own -> {
                log("the Gradle daemon that answered for ${asked.build} is not marked by this worker's agent, so the task runs")
                Answer.FAILED
            }

            else -> failed(asked, failure)
        }
    }

    private fun failed(asked: Asked, failure: String): Answer {
        route.failed(asked.build, failure)
        log("sync of ${asked.build} through the Tooling API failed, so the task runs: $failure")
        return Answer.FAILED
    }

    private enum class Answer { YES, NO, FAILED, STOPPED }

    @OptIn(ExperimentalPathApi::class)
    private fun fetch(asked: Asked, output: Path, limit: Duration, stop: CompletableFuture<Unit>, own: Boolean): String? =
        try {
            val started = clock()
            val fetched = models.fetch(asked.build, asked.arguments, output, limit, stop, own)
            val stale = stale(fetched, asked.root, started)
            if (stale == null) {
                write(fetched, asked.out)
            }
            stale
        } catch (failure: Throwable) {
            asked.out.deleteRecursively()
            asked.out.createDirectories()
            causes(failure)
        }

    private fun stale(fetched: Map<String, String>, root: Path, started: Instant): String? =
        fetched.entries.firstNotNullOfOrNull { (key, json) ->
            val read = SCRIPT.find(json.take(SCRIPT_WITHIN))
            val script = read?.let { root.resolve(STRINGS.decodeFromString<String>("\"${it.groupValues[1]}\"")) }
            val changed =
                script != null && sha256(script.readBytes()) != read.groupValues[2] && script.getLastModifiedTime().toInstant() <= started
            "Gradle returned the model of ${key.removePrefix(PROJECT)} from before $script changed".takeIf { changed }
        }

    private fun write(fetched: Map<String, String>, out: Path) {
        fetched.forEach { (key, json) ->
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
private const val FAILURE_LENGTH = 600
private const val OWN_DAEMON = "a Gradle daemon of its own"
private const val SHARED_DAEMONS = "the build's Gradle daemons"

private val SCRIPT = Regex(""""script":"((?:[^"\\]|\\.)*)","read":"([0-9a-f]+)"""")
private const val SCRIPT_WITHIN = 4_096
private val STRINGS = kotlinx.serialization.json.Json
