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

package com.toasttab.entangler

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class Directories(
    val logs: Path,
    val cache: Path,
    val run: Path,
    val config: Path
)

internal class Home(
    val root: Path,
    val port: Int,
    directories: Directories
) {
    val source: Boolean = !root.resolve(WORKER_JAR).exists()
    private val distribution: Path = if (source) root.resolve("build/install/worker") else root
    val run: Path = directories.run
    val socket: Path = run.resolve("worker.sock")
    val lock: Path = run.resolve("worker.lock")

    val given: Path = run.resolve("given")

    val stamp: Path = run.resolve("stamp")
    val mode: Path = directories.config.resolve("mode")

    val route: Path = directories.config.resolve("route")

    val routeSeed: Path = directories.config.resolve("route-seed")
    val logs: Path = directories.logs
    val update: Path = directories.cache.resolve("update.json")
    val cache: Path = directories.cache
    val scratch: Path = directories.cache.resolve("tmp")
    val sync: Path = directories.cache.resolve("sync")
    val syncScript: Path = distribution.resolve("sync/model.init.gradle")
    val syncLogic: Path = distribution.resolve("sync")

    val shippedAgent: Path = distribution.resolve("agent/gradle-agent.jar")

    /**
     * Keep the agent jar outside the installation. A rebuild can remove it while a Gradle daemon is starting, and the
     * JVM won't start without it.
     */
    val agent: Path = directories.config.resolve("gradle-agent.jar")

    val extensions: Path = root.resolve("extensions")
    val tools: Path = distribution.resolve("tools")
    val launcher: Path = root.resolve("bin/entangle")

    val extensionJars: List<Path> =
        runCatching { extensions.listDirectoryEntries().filter { JAR_ENDINGS.any(it.name::endsWith) }.sorted() }.getOrDefault(emptyList())

    fun syncJars(): List<Path> =
        jarsIn(syncLogic) + extensionJars
}

private val JAR_ENDINGS = listOf(".jar", ".JAR")

private fun jarsIn(directory: Path): List<Path> =
    runCatching { directory.listDirectoryEntries("*.jar").sorted() }.getOrDefault(emptyList())

internal fun homeOf(root: Path, environment: Map<String, String>): Home? {
    val named = DIRECTORIES.map { environment[it]?.takeIf(String::isNotEmpty)?.let(Path::of) ?: return null }
    val port = environment[PORT]?.toIntOrNull() ?: return null
    return Home(root, port, Directories(named[0], named[1], named[2], named[3]))
}

private const val WORKER_JAR = "lib/worker.jar"
private const val PORT = "ENTANGLER_PORT"

internal const val RUNTIME = "ENTANGLER_RUNTIME"
private val DIRECTORIES = listOf("ENTANGLER_LOGS", "ENTANGLER_CACHE", RUNTIME, "ENTANGLER_CONFIG")
