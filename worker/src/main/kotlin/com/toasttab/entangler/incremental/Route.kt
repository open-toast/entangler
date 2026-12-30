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

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText

internal class Route(
    private val enabled: Boolean,
    private val agent: Path,
    private val record: Path,
    private val userHome: Path,
    private val identity: (List<Path>) -> String,
    private val clock: () -> Instant,
) {
    private class Facts(
        val version: String,
        val isolated: Boolean,
        val settings: String
    )

    private val facts = ConcurrentHashMap<Path, Facts>()
    private val failures = ConcurrentHashMap<Path, String>()
    private val last = ConcurrentHashMap<Path, String>()

    private val known: List<String> by lazy {
        JarFile(agent.toFile()).use { jar -> jar.getInputStream(jar.getEntry(VERSIONS)).reader().readLines().filter(String::isNotBlank) }
    }

    fun declined(build: Path): String? {
        val reported = facts[build]
        return when {
            !enabled -> "setting off"
            failures[build] != null -> "${failures[build]}, so the task runs until the worker restarts"
            reported == null -> "no sync of this build by this worker has said whether Isolated Projects is active"
            !reported.isolated -> "Isolated Projects is not active in the build"
            !agent.exists() -> "the installation has no $agent"
            reported.version !in known -> "Gradle ${reported.version} is not a version the agent knows"
            reported.settings != settings(build) -> "a Gradle properties file changed since Isolated Projects was reported active"
            else -> null
        }
    }

    fun learn(build: Path, out: Path, route: String) {
        val reported = runCatching { REPORT.decodeFromString<RootReport>(out.resolve(ROOT).readText()).gradle }.getOrNull()
        if (reported == null) {
            facts.remove(build)
        } else {
            facts[build] = Facts(reported.version, reported.isolated, settings(build))
        }
        last[build] = "$route at ${clock()}"
    }

    fun failed(build: Path, cause: String) {
        failures[build] = "a sync through the Tooling API failed at ${clock()} ($cause)"
    }

    fun agentFailure(): String? {
        val lines = runCatching { record.readLines() }.getOrDefault(emptyList()).map { it.substringAfter(' ') }
        val started = lines.indexOfLast { it.startsWith(ACTIVE) || it.startsWith(INACTIVE) }
        val refused = lines.drop(started.coerceAtLeast(0)).firstOrNull { it.startsWith(INACTIVE) || it.startsWith(UNCHANGED) }
        return when {
            started < 0 -> "the agent recorded nothing in $record"
            refused != null -> "the agent recorded: $refused"
            else -> null
        }
    }

    fun describe(): List<String> =
        last.keys.sorted().map { build ->
            "$build: last synced by ${last[build]}, next by ${declined(build)?.let { "$TASK_ROUTE ($it)" } ?: TOOLING_ROUTE}"
        }

    private fun settings(build: Path): String =
        identity(listOf(build.resolve(PROPERTIES), userHome.resolve(PROPERTIES), build.resolve(WRAPPER_PROPERTIES)))
}

internal fun gradleUserHome(environment: Map<String, String>): Path =
    environment["GRADLE_USER_HOME"]?.let(Path::of) ?: Path.of(System.getProperty("user.home"), ".gradle")

@Serializable
private class RootReport @SkippedByGeneratedSerializer constructor() {
    val gradle: GradleReport? = null
}

@Serializable
private class GradleReport @SkippedByGeneratedSerializer constructor() {
    val version: String = ""
    val isolated: Boolean = false
}

private val REPORT = Json { ignoreUnknownKeys = true }

internal const val TASK_ROUTE = "the task"

internal const val TOOLING_ROUTE = "the Tooling API"

private const val ROOT = "%.json"
private const val PROPERTIES = "gradle.properties"
private const val WRAPPER_PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"

private const val VERSIONS = "com/toasttab/entangler/gradleagent/versions"
private const val ACTIVE = "active:"
private const val INACTIVE = "inactive:"
private const val UNCHANGED = "unchanged "

internal const val AGENT_RECORD = "gradle-agent.record"
