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

import com.toasttab.entangler.SyncRoute
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Route(
    private val setting: () -> SyncRoute,
    private val dedicated: Boolean,
    private val agent: Path,
    private val kept: Path,
    private val userHome: Path,
    private val identity: (List<Path>) -> String,
    private val clock: () -> Instant,
) {
    @Serializable
    private class Facts(
        val version: String,
        val isolated: Boolean,
        val marker: String?,
        val settings: String
    )

    private val facts = ConcurrentHashMap<Path, Facts>()

    private fun known(build: Path): Facts? =
        facts[build] ?: runCatching { REPORT.decodeFromString<Facts>(file(build).readText()) }.getOrNull()?.also { facts.putIfAbsent(build, it) }

    private fun file(build: Path): Path =
        kept.resolve(sha256(build.toString()).take(KEPT_NAME))

    private fun keep(build: Path, learned: Facts?) {
        try {
            if (learned == null) {
                file(build).deleteIfExists()
            } else {
                kept.createDirectories()
                file(build).writeText(REPORT.encodeToString(learned))
            }
        } catch (_: IOException) {
        }
    }
    private val failures = ConcurrentHashMap<Path, String>()

    private val shared = ConcurrentHashMap.newKeySet<Path>()
    private val slow = ConcurrentHashMap<Path, Instant>()
    private val once = ConcurrentHashMap.newKeySet<Path>()
    private val last = ConcurrentHashMap<Path, String>()

    private val known: List<String> by lazy { listed(VERSIONS) }

    val revision: String by lazy { listed(REVISION).firstOrNull().orEmpty() }

    val accepted: List<String> by lazy { listOf(revision) + listed(SERVES) }

    val drawing: Boolean
        get() = setting() == SyncRoute.HALF

    val argument: String = "-javaagent:$agent".let { if (' ' in it) "\"$it\"" else it }

    fun declined(build: Path): String? {
        val reported = known(build)
        return when {
            setting() == SyncRoute.OFF -> "the route is off"

            build in once -> "the last sync through the Tooling API left what it was asked for as it was, so the task runs once"

            build in shared -> "${failures[build]} and the task sync after it failed as well, so the task runs until one goes through"

            failures[build] != null -> "${failures[build]}, so the task runs until the worker restarts"

            slow[build]?.let { clock() < it } == true ->
                "a sync through the Tooling API took longer than its limit, so the task runs until ${slow[build]}"

            reported == null -> "no sync of this build has said whether Isolated Projects is active"

            !reported.isolated -> "Isolated Projects is not active in the build"

            !agent.exists() -> "there is no $agent"

            reported.version !in known -> "Gradle ${reported.version} is not a version the agent knows"

            reported.marker != null && reported.marker !in accepted ->
                "the build's Gradle daemons load revision ${reported.marker} of the agent and this worker ships revision $revision, " +
                    "so the task runs until a daemon started since answers it"

            reported.settings != settings(build) -> "a Gradle properties file changed since Isolated Projects was reported active"

            else -> null
        }
    }

    fun shared(build: Path): Boolean =
        !dedicated && known(build)?.marker in accepted

    fun marker(build: Path): String? =
        known(build)?.marker

    fun learn(build: Path, out: Path, route: String, byTask: Boolean) {
        val learned =
            runCatching {
                REPORT.decodeFromString<RootReport>(out.resolve(ROOT).readText()).gradle?.let {
                    val marker = if (byTask) out.resolve(DAEMON_AGENT).readText().ifEmpty { null } else known(build)?.marker
                    Facts(it.version, it.isolated, marker, settings(build))
                }
            }.getOrNull()
        if (learned == null) {
            facts.remove(build)
        } else {
            facts[build] = learned
        }
        keep(build, learned)
        if (byTask) {
            once.remove(build)
        }
        if (byTask && shared.remove(build)) {
            failures.remove(build)
        }
        last[build] = "$route at ${clock()}"
    }

    /**
     * Check [root] on every Tooling API request for [build]. The Gradle version can change or Isolated Projects can turn
     * off without any change to the files used to validate the cached settings.
     */
    fun contradicted(build: Path, root: String?): String? {
        val now = runCatching { REPORT.decodeFromString<RootReport>(root.orEmpty()).gradle }.getOrNull()
        val version = known(build)?.version
        return when {
            now == null -> "$CONTRADICTED the root project's model does not say whether Isolated Projects is active"
            !now.isolated -> "$CONTRADICTED Isolated Projects is not active in the build"
            now.version != version -> "$CONTRADICTED the build runs Gradle ${now.version}, not $version"
            else -> null
        }
    }

    fun forget(build: Path) {
        facts.remove(build)
        keep(build, null)
    }

    fun failed(build: Path, cause: String) {
        shared.remove(build)
        failures[build] = "a sync through the Tooling API failed at ${clock()} ($cause)"
    }

    fun acquitted(build: Path) {
        shared.add(build)
    }

    fun slow(build: Path, period: Duration) {
        slow[build] = clock() + period
    }

    fun once(build: Path) {
        once.add(build)
    }

    fun describe(): List<String> =
        listOf("the agent: add $argument to org.gradle.jvmargs in ${userHome.resolve(PROPERTIES)} for a build's own Gradle daemons to load it") +
            builds()

    private fun builds(): List<String> =
        last.keys.sorted().map { build ->
            val declined = declined(build)
            val next =
                when {
                    declined != null -> "$TASK_ROUTE ($declined)"
                    shared(build) -> "$TOOLING_ROUTE on the build's Gradle daemons"
                    dedicated -> "$TOOLING_ROUTE on a Gradle daemon kept for this checkout's syncs"
                    else -> "$TOOLING_ROUTE on its own Gradle daemon, beside the build's: add $argument to org.gradle.jvmargs to share them"
                }
            "sync of $build: last synced by ${last[build]}, next by $next"
        }

    private fun settings(build: Path): String =
        identity(listOf(build.resolve(PROPERTIES), userHome.resolve(PROPERTIES), build.resolve(WRAPPER_PROPERTIES)))

    private fun listed(name: String): List<String> =
        runCatching {
            JarFile(agent.toFile()).use { jar -> jar.getInputStream(jar.getEntry(name)).reader().readLines().filter(String::isNotBlank) }
        }.getOrDefault(emptyList())
}

/**
 * Never delete [stable], even briefly. A Gradle daemon can start during a rebuild, and the JVM won't start if the agent jar
 * is missing.
 */
internal fun installAgent(shipped: Path, stable: Path): String? =
    try {
        if (shipped.exists() && !(stable.exists() && Files.mismatch(shipped, stable) == -1L)) {
            stable.parent.createDirectories()
            val written = Files.createTempFile(stable.parent, stable.fileName.toString(), ".part")
            Files.copy(shipped, written, StandardCopyOption.REPLACE_EXISTING)
            Files.move(written, stable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        null
    } catch (failure: IOException) {
        "the agent's jar could not be put at $stable: $failure"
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

internal const val CONTRADICTED = "Gradle answered otherwise than the build was known:"

internal const val TASK_ROUTE = "the task"

internal const val TOOLING_ROUTE = "the Tooling API"

internal const val FALLBACK_ROUTE = "the task after the Tooling API"

private const val ROOT = "%.json"

internal const val DAEMON_AGENT = "daemon-agent"
private const val PROPERTIES = "gradle.properties"
private const val KEPT_NAME = 16
private const val WRAPPER_PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"

private const val VERSIONS = "com/toasttab/entangler/gradleagent/versions"

private const val REVISION = "com/toasttab/entangler/gradleagent/revision"

private const val SERVES = "com/toasttab/entangler/gradleagent/serves"
