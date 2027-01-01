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

import com.toasttab.entangler.analyzer.api.sha256
import org.gradle.tooling.BuildAction
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.ResultHandler
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun interface ModelSource {
    fun fetch(
        build: Path,
        arguments: List<String>,
        output: Path,
        limit: Duration,
        stop: CompletableFuture<Unit>,
        own: Boolean
    ): Map<String, String>
}

internal const val TOOK_LONGER = "took longer than "

internal class StoppedException(
    message: String
) : RuntimeException(message)

/**
 * Gradle 9.9.4 ignores cancellation during project configuration. If the build is still running ten seconds after
 * cancellation, Gradle shuts down the daemon.
 */
internal class ToolingModels(
    private val agent: Path,
    private val agents: List<String>,
    private val key: String,
    private val idle: Duration,
    private val grace: Duration,
    private val heap: String?,
    private val action: (ArrayList<String>, String) -> BuildAction<HashMap<String, String>>,
) : ModelSource {
    private val connections = ConcurrentHashMap<Path, ProjectConnection>()

    override fun fetch(
        build: Path,
        arguments: List<String>,
        output: Path,
        limit: Duration,
        stop: CompletableFuture<Unit>,
        own: Boolean,
    ): Map<String, String> {
        val connection = connections.computeIfAbsent(build) { GradleConnector.newConnector().forProjectDirectory(it.toFile()).connect() }
        val cancellation = GradleConnector.newCancellationTokenSource()
        val done = CompletableFuture<Map<String, String>>()
        val environment = syncEnvironment(System.getenv())
        Files.newOutputStream(output).use { printed ->
            val request =
                connection
                    .action(action(ArrayList(agents), key))
                    .withArguments(
                        arguments - QUIET + OPTIONS + if (own) listOf("-Dorg.gradle.daemon.idletimeout=${idle.toMillis()}") else emptyList()
                    )
                    .setEnvironmentVariables(environment)
                    .setJavaHome(File(environment.getValue(JAVA_HOME)))
                    .setStandardOutput(printed)
                    .setStandardError(printed)
                    .withCancellationToken(cancellation.token())
            if (own) {
                request.addJvmArguments(
                    listOf("-javaagent:$agent", "$KEPT_FOR${sha256(build.toString()).take(KEPT_LENGTH)}") +
                        heap?.let { listOf(INITIAL_HEAP, "-Xmx$it") }.orEmpty()
                )
            }
            request.run(Completing(done))
            val ended = done.handle { _, _ -> }
            val late =
                try {
                    CompletableFuture.anyOf(ended, stop).get(limit.toMillis(), TimeUnit.MILLISECONDS)
                    false
                } catch (_: TimeoutException) {
                    true
                }
            if (!ended.isDone) {
                cancellation.cancel()
                try {
                    ended.get(grace.toMillis(), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    connections.remove(build)
                }
            }
            if (late) {
                throw StoppedException("$TOOK_LONGER${limit.toSeconds()} s")
            }
        }
        if (stop.isDone) {
            throw StoppedException("stopped")
        }
        try {
            return done.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }
}

internal fun syncEnvironment(environment: Map<String, String>): Map<String, String> =
    mapOf(JAVA_HOME to System.getProperty("java.home")) + environment

private class Completing(
    private val done: CompletableFuture<Map<String, String>>
) : ResultHandler<HashMap<String, String>> {
    override fun onComplete(result: HashMap<String, String>) {
        done.complete(result)
    }

    override fun onFailure(failure: GradleConnectionException) {
        done.completeExceptionally(failure)
    }
}

private val OPTIONS =
    listOf(
        "-Dorg.gradle.internal.isolated-projects.caching=tooling",
        "-Dorg.gradle.internal.isolated-projects.configure-on-demand=tooling",
    )

private const val QUIET = "-q"

private const val JAVA_HOME = "JAVA_HOME"

private const val KEPT_FOR = "-Dentangler.sync.daemon="
private const val KEPT_LENGTH = 16

/**
 * Override the build's initial heap when setting the daemon's maximum. The JVM won't start if the inherited initial
 * heap exceeds that maximum.
 */
private const val INITIAL_HEAP = "-Xms256m"

internal val CANCEL_GRACE: Duration = Duration.ofSeconds(30)
