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
import com.toasttab.entangler.workspace.SyncRunner
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

internal class IncrementalRunner(
    private val task: SyncRunner,
    private val route: Route,
    private val models: ModelSource,
    private val log: (String) -> Unit,
) : SyncRunner {
    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        val asked = Asked.of(command) ?: return task.run(command, directory, output, limit, stop)
        if (route.declined(asked.build) == null) {
            val failure = fetch(asked, output, limit, stop)
            if (failure == null) {
                route.learn(asked.build, asked.out, TOOLING_ROUTE)
                return 0
            }
            if (stop.isDone) {
                return TIMED_OUT
            }
            route.failed(asked.build, failure)
            log("sync of ${asked.build} through the Tooling API failed, so the task runs: $failure")
        }
        val exit = task.run(command, directory, output, limit, stop)
        if (exit == 0) {
            route.learn(asked.build, asked.out, TASK_ROUTE)
        }
        return exit
    }

    override fun routes(): List<String> =
        route.describe()

    @OptIn(ExperimentalPathApi::class)
    private fun fetch(asked: Asked, output: Path, limit: Duration, stop: CompletableFuture<Unit>): String? =
        try {
            val fetched = models.fetch(asked.build, asked.arguments, output, limit, stop)
            val refused = route.agentFailure()
            if (refused == null) {
                write(fetched, asked.out)
            }
            refused
        } catch (failure: Exception) {
            asked.out.deleteRecursively()
            asked.out.createDirectories()
            causes(failure)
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
    val arguments: List<String>
) {
    companion object {
        fun of(command: List<String>): Asked? {
            val out = command.firstOrNull { it.startsWith(OUT) }?.removePrefix(OUT)
            val project = command.indexOf("-p")
            if (out == null || project < 0 || project + 1 >= command.size || TASK !in command) {
                return null
            }
            val arguments =
                command.filterIndexed { index, argument ->
                    index != 0 && index != project && index != project + 1 && argument != TASK
                }
            return Asked(Path.of(command[project + 1]), Path.of(out), arguments)
        }
    }
}

private const val OUT = "-Dentangler.out="
private const val TASK = "entanglerModel"
private const val FAILURE_LENGTH = 600
