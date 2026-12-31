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

import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal enum class Mode {
    ON,
    OFF,
}

internal enum class SyncRoute {
    OFF,

    ON,

    HALF,
}

internal class Settings(
    private val home: Home,
    environment: Map<String, String>
) {
    val editWait: Duration = Duration.ofMillis(environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400)
    val stopWait: Duration = Duration.ofMillis(environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000)

    val taskWait: Duration = Duration.ofMillis(environment["ENTANGLER_TASK_WAIT_MS"]?.toLongOrNull() ?: 15_000)

    /** The maximum number of compiler sessions each type-aware analyzer keeps open, one per module classpath. */
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 12

    val sessionIdle: Duration = Duration.ofMinutes(environment["ENTANGLER_SESSION_IDLE_MINUTES"]?.toLongOrNull() ?: 30)

    val agentIdle: Duration = Duration.ofMinutes(environment["ENTANGLER_AGENT_IDLE_MINUTES"]?.toLongOrNull() ?: AGENT_IDLE_MINUTES)

    val agentLimit: Int = environment["ENTANGLER_AGENT_SESSIONS"]?.toIntOrNull()?.coerceAtLeast(1) ?: AGENT_SESSIONS

    val warmUpRuns: Int = environment["ENTANGLER_WARM_UP_RUNS"]?.toIntOrNull() ?: 150

    val idleLimit: Duration = Duration.ofMinutes(environment["ENTANGLER_IDLE_MINUTES"]?.toLongOrNull() ?: 120)

    private val routeNamed: SyncRoute? = environment[ROUTE_VARIABLE]?.let(::routeNamed)

    @Volatile
    private var routeSaved: SyncRoute? = home.route.takeIf { it.exists() }?.readText()?.let(::routeNamed)

    val syncQuiet: Duration = Duration.ofMillis(environment["ENTANGLER_SYNC_QUIET_MILLIS"]?.toLongOrNull() ?: SYNC_QUIET_MILLIS)

    val syncDaemonIdle: Duration =
        Duration.ofMinutes(environment["ENTANGLER_SYNC_DAEMON_IDLE_MINUTES"]?.toLongOrNull() ?: SYNC_DAEMON_IDLE_MINUTES)

    val syncDaemonOwn: Boolean = environment["ENTANGLER_SYNC_DAEMON"]?.trim()?.lowercase() == "own"

    val syncDaemonHeap: String? = environment["ENTANGLER_SYNC_DAEMON_HEAP"]?.trim()?.takeIf { HEAP.matches(it) }

    @Volatile
    private var current: Mode = home.mode.takeIf { it.exists() }?.readText()?.let(::named) ?: Mode.ON

    fun mode(): Mode =
        current

    fun mode(requested: String): Mode? {
        val mode = named(requested) ?: return null
        home.mode.parent.createDirectories()
        home.mode.writeText("${mode.name.lowercase()}\n")
        current = mode
        return mode
    }

    private fun named(text: String): Mode? =
        Mode.entries.firstOrNull { it.name == text.trim().uppercase() }

    fun route(): SyncRoute =
        routeNamed ?: routeSaved ?: SyncRoute.OFF

    fun routeSource(): String =
        if (routeNamed != null) {
            ROUTE_VARIABLE
        } else if (routeSaved != null) {
            "the saved setting"
        } else {
            "the default"
        }

    fun route(requested: String): SyncRoute? {
        val route = routeNamed(requested) ?: return null
        home.route.parent.createDirectories()
        home.route.writeText("${route.name.lowercase()}\n")
        routeSaved = route
        return route
    }

    private fun routeNamed(text: String): SyncRoute? =
        when (text.trim().lowercase()) {
            in ROUTE_ON -> SyncRoute.ON
            in ROUTE_OFF -> SyncRoute.OFF
            "half" -> SyncRoute.HALF
            else -> null
        }
}

private const val AGENT_IDLE_MINUTES = 20L

private const val AGENT_SESSIONS = 8

private const val ROUTE_VARIABLE = "ENTANGLER_INCREMENTAL_SYNC"
private val ROUTE_ON = setOf("on", "true", "yes", "1")
private val ROUTE_OFF = setOf("off", "false", "no", "0")
private const val SYNC_DAEMON_IDLE_MINUTES = 30L
private const val SYNC_QUIET_MILLIS = 2_000L
private val HEAP = Regex("[1-9][0-9]*[gG]|[3-9][0-9]{2,}[mM]|[1-9][0-9]{3,}[mM]")
