package com.toasttab.entangler

import java.nio.file.Path
import java.util.concurrent.TimeUnit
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
    val editWaitMillis: Long = environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400
    val stopWaitMillis: Long = environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000

    val taskWaitMillis: Long = environment["ENTANGLER_TASK_WAIT_MS"]?.toLongOrNull() ?: 15_000

    /** The maximum number of compiler sessions each type-aware analyzer keeps open, one per module classpath. */
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 12

    val sessionIdleMillis: Long = TimeUnit.MINUTES.toMillis(environment["ENTANGLER_SESSION_IDLE_MINUTES"]?.toLongOrNull() ?: 30)

    val resultTtlMillis: Long = TimeUnit.DAYS.toMillis(environment["ENTANGLER_RESULT_DAYS"]?.toLongOrNull() ?: 14)

    val metricDays: Long = environment["ENTANGLER_METRIC_DAYS"]?.toLongOrNull() ?: 400

    val threads: Int = environment["ENTANGLER_THREADS"]?.toIntOrNull() ?: (Runtime.getRuntime().availableProcessors() * 4 / 3).coerceIn(2, 32)

    val repoCheckThreads: Int = environment["ENTANGLER_REPO_CHECK_THREADS"]?.toIntOrNull() ?: 8

    private val modes = Fresh<Path, Mode>(FRESH_MILLIS)

    fun mode(): Mode =
        modes.get(home.mode) { file -> Mode.entries.firstOrNull { file.exists() && it.name == file.readText().trim().uppercase() } ?: Mode.ON }

    fun mode(requested: String): Mode? {
        val mode = Mode.entries.firstOrNull { it.name == requested.uppercase() } ?: return null
        home.mode.writeText("${mode.name.lowercase()}\n")
        modes.clear()
        return mode
    }
}
