package com.toasttab.entangler

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Home(
    val root: Path
) {
    val run: Path = root.resolve("var/run")
    val socket: Path = run.resolve("worker.sock")
    val lock: Path = run.resolve("worker.lock")
    private val port: Path = root.resolve("var/port")
    val mode: Path = root.resolve("var/mode")
    val update: Path = root.resolve("var/update.json")
    val commit: Path = root.resolve("build/dist/commit")
    val cache: Path = root.resolve("var/cache")
    val logs: Path = root.resolve("var/log")
    val tools: Path = root.resolve("var/tools")
    val scratch: Path = root.resolve("var/tmp")
    val sync: Path = root.resolve("var/sync")
    val syncScript: Path = root.resolve("build/dist/sync/model.init.gradle")
    val syncLogic: Path = root.resolve("build/dist/sync/sync.jar")
    val bridges: Path = root.resolve("build/dist/bridges")
    val launcher: Path = root.resolve("bin/entangle")

    fun httpPort(): Int =
        port.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: DEFAULT_PORT.also { port.writeText("$it\n") }
}

private const val DEFAULT_PORT = 47912
