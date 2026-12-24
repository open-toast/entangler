package com.toasttab.entangler

import java.nio.file.Path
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
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 3

    fun mode(): Mode =
        read(home.mode, Mode.entries) ?: Mode.ON

    fun detektPath(): EnginePath =
        read(home.detektPath, EnginePath.entries) ?: EnginePath.BRIDGE

    fun lintPath(): EnginePath =
        read(home.lintPath, EnginePath.entries) ?: EnginePath.BRIDGE

    private fun <T : Enum<T>> read(file: Path, values: List<T>): T? =
        file.takeIf { it.exists() }?.readText()?.trim()?.uppercase()?.let { name -> values.firstOrNull { it.name == name } }
}
