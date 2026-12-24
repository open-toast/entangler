package com.toasttab.entangler

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText

internal enum class Mode {
    ON,

    SHADOW,
    OFF,
}

internal enum class EnginePath {
    BRIDGE,

    CLI,

    VERIFY,
}

internal class Settings(private val home: Home, environment: Map<String, String>) {
    val editWaitMillis: Long = environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400
    val stopWaitMillis: Long = environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000

    /** The maximum number of compiler sessions each type-aware analyzer keeps open, one per module classpath. */
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 12

    val sessionIdleMillis: Long = TimeUnit.MINUTES.toMillis(environment["ENTANGLER_SESSION_IDLE_MINUTES"]?.toLongOrNull() ?: 30)

    val resultTtlMillis: Long = TimeUnit.DAYS.toMillis(environment["ENTANGLER_RESULT_DAYS"]?.toLongOrNull() ?: 14)

    val metricDays: Long = environment["ENTANGLER_METRIC_DAYS"]?.toLongOrNull() ?: 400

    val threads: Int = environment["ENTANGLER_THREADS"]?.toIntOrNull() ?: (Runtime.getRuntime().availableProcessors() * 4 / 3).coerceIn(2, 32)

    val repoCheckThreads: Int = environment["ENTANGLER_REPO_CHECK_THREADS"]?.toIntOrNull() ?: 8

    val keepWarmMillis: Long = TimeUnit.SECONDS.toMillis(environment["ENTANGLER_KEEP_WARM_SECONDS"]?.toLongOrNull() ?: 0)

    private val switches = Fresh<Path, String>(FRESH_MILLIS)

    fun refresh() {
        switches.clear()
    }

    fun mode(): Mode =
        read(home.mode, Mode.entries) ?: Mode.ON

    fun detektPath(): EnginePath =
        read(home.detektPath, EnginePath.entries) ?: EnginePath.BRIDGE

    fun lintPath(): EnginePath =
        read(home.lintPath, EnginePath.entries) ?: EnginePath.BRIDGE

    private fun <T : Enum<T>> read(file: Path, values: List<T>): T? {
        val name = switches.get(file) { if (it.exists()) it.readText().trim().uppercase() else "" }
        return values.firstOrNull { it.name == name }
    }
}
