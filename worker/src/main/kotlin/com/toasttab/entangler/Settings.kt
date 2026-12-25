package com.toasttab.entangler

import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal enum class Mode {
    ON,
    OFF,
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

    val warmUpRuns: Int = environment["ENTANGLER_WARM_UP_RUNS"]?.toIntOrNull() ?: 150

    val idleLimit: Duration = Duration.ofMinutes(environment["ENTANGLER_IDLE_MINUTES"]?.toLongOrNull() ?: 120)

    private val modes = Fresh<Path, Mode>(FRESH)

    fun mode(): Mode =
        modes.get(home.mode) { file -> Mode.entries.firstOrNull { file.exists() && it.name == file.readText().trim().uppercase() } ?: Mode.ON }

    fun mode(requested: String): Mode? {
        val mode = Mode.entries.firstOrNull { it.name == requested.uppercase() } ?: return null
        home.mode.writeText("${mode.name.lowercase()}\n")
        modes.clear()
        return mode
    }
}
