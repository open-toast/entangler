package com.toasttab.entangler.client

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.useLines

/** Paths to the worker's files and the to-do app's checkouts in an entangler checkout. */
class Installation(
    val home: Path
) {
    val socket: Path = home.resolve("var/run/worker.sock")
    val launcher: Path = home.resolve("bin/entangle")
    val events: Path = home.resolve("var/log/events.jsonl")
    val fixture: Path = home.resolve("regression/todo")
    val checkouts: Path = home.resolve("var/regression")
    val main: Path = checkouts.resolve("todo")
    val worktree: Path = checkouts.resolve("todo-work")

    /** Returns the worker's log events for [session], oldest first, or an empty list if the log is missing. */
    fun eventsOf(session: String): List<JsonObject> =
        if (events.exists()) events.useLines { lines -> objects(lines.filter { session in it }) } else emptyList()

    companion object {
        /**
         * Returns the installation in the nearest directory at or above [start] that contains an
         * executable launcher. Throws if none is found.
         */
        fun above(start: Path): Installation =
            generateSequence(start.toAbsolutePath()) { it.parent }
                .firstOrNull { it.resolve("bin/entangle").isExecutable() }
                ?.let { Installation(it.toRealPath()) }
                ?: error("no entangler checkout at or above $start")

        /** Returns the installation where the running program was built. */
        fun current(): Installation =
            above(Path.of(Installation::class.java.protectionDomain.codeSource.location.toURI()))
    }
}
