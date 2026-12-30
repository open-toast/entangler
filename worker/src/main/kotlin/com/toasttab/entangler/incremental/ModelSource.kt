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

import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.ResultHandler
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun interface ModelSource {
    fun fetch(build: Path, arguments: List<String>, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Map<String, String>
}

internal class StoppedException(
    message: String
) : RuntimeException(message)

/**
 * Let an unwanted fetch finish unless it times out. Cancelling it shuts down the Gradle 9.9.4 daemon ten seconds later and
 * loses its in-memory cache.
 */
internal class ToolingModels(
    private val agent: Path,
    private val record: Path,
    private val heap: String,
    private val idle: Duration,
    private val grace: Duration,
) : ModelSource {
    private val connections = ConcurrentHashMap<Path, ProjectConnection>()

    override fun fetch(build: Path, arguments: List<String>, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Map<String, String> {
        val connection = connections.computeIfAbsent(build) { GradleConnector.newConnector().forProjectDirectory(it.toFile()).connect() }
        val cancellation = GradleConnector.newCancellationTokenSource()
        val done = CompletableFuture<Map<String, String>>()
        Files.newOutputStream(output).use { printed ->
            connection
                .action(SyncAction())
                .withArguments(arguments + OPTIONS + "-Dorg.gradle.daemon.idletimeout=${idle.toMillis()}")
                .addJvmArguments("-Xmx$heap", "-Xms$FLOOR", "-javaagent:$agent=$record")
                .setStandardOutput(printed)
                .setStandardError(printed)
                .withCancellationToken(cancellation.token())
                .run(Completing(done))
            val ended = done.handle { _, _ -> }
            try {
                ended.get(limit.toMillis(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                cancellation.cancel()
                try {
                    ended.get(grace.toMillis(), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    connections.remove(build)
                }
                throw StoppedException("took longer than ${limit.toSeconds()} s")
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

private class Completing(
    private val done: CompletableFuture<Map<String, String>>
) : ResultHandler<Map<String, String>> {
    override fun onComplete(result: Map<String, String>) {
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

/**
 * Override the build's initial heap when setting the daemon's maximum. The JVM won't start if the inherited initial heap
 * exceeds that maximum.
 */
private const val FLOOR = "256m"

internal val CANCEL_GRACE: Duration = Duration.ofSeconds(30)
