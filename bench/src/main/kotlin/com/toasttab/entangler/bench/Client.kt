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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.text
import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readLines

internal data class Analysis(
    val analyzer: String,
    val outcome: String,
    val cached: Boolean,
    val total: Double,
    val inside: Double,
    val found: List<JsonElement>,
    val note: String?,
)

internal data class Verdict(
    val outcome: String,
    val found: List<JsonElement>,
)

internal data class Memory(
    val used: Int,
    val committed: Int,
    val metaspace: Int,
)

internal interface Exchange : AutoCloseable {
    fun exchange(line: String): String
}

internal class Client(
    val installation: Installation,
    val time: Time,
    private val ask: (String) -> String,
    val start: () -> Unit,
    val requireTelling: () -> Unit,
    val eventsOf: (String) -> List<LoggedEvent>,
    private val runner: (List<String>, Path?, String) -> Ran,
    private val http: (URI, String) -> Unit,
    val connect: (List<String>) -> Exchange,
) {
    val files: Path = installation.home.resolve("bench/todo-files.txt")

    val hookUrl: URI by lazy { URI("http://127.0.0.1:${installation.port}/hook/claude") }

    fun status(): String =
        ask("CMD status\n")

    fun run(command: List<String>, directory: Path? = null, input: String = ""): Ran =
        runner(command, directory, input)

    fun sources(named: Path?, worktree: Path): List<Path> =
        listed(named ?: files, worktree)

    fun check(path: Path, content: String): List<Analysis> =
        analysesOf(ask("CHECK ${content.toByteArray().size} $path\n$content"))

    fun analyzers(path: Path, content: String): List<String> {
        val wired = check(path, content).map { it.analyzer }
        return ANALYZERS.filter { it in wired }
    }

    fun settle() {
        while (IDLE !in status()) {
            time.pause(SETTLE_POLL)
        }
    }

    fun pid(): String =
        pidOf(status()) ?: error("the worker's status names no process")

    fun jdkTools(): Path =
        Path.of(run(listOf("ps", "-o", "comm=", "-p", pid())).output.trim()).parent

    fun resident(): Int =
        (run(listOf("ps", "-o", "rss=", "-p", pid())).output.trim().toIntOrNull() ?: 0) / KB_PER_MB

    fun post(event: JsonObject): Double =
        time.timed { http(hookUrl, event.toString()) }.first
}

internal fun clientOf(installation: Installation): Client {
    val worker = Worker(installation)
    val runner = { command: List<String>, directory: Path?, input: String -> run(command, directory, input = input) }
    return Client(installation, SystemTime, worker::ask, worker::start, worker::requireTelling, worker::eventsOf, runner, ::post, ::Served)
}

internal fun analysesOf(reply: String): List<Analysis> =
    Json.parseToJsonElement(reply).jsonObject.items("analyses").filterIsInstance<JsonObject>().map { analysis ->
        Analysis(
            analyzer = analysis.text("analyzer").orEmpty(),
            outcome = analysis.text("outcome").orEmpty(),
            cached = analysis.has("cached"),
            total = (analysis.number("totalMicros") ?: 0.0) / MICROS_PER_MILLI,
            inside = (analysis.number("runMicros") ?: 0.0) / MICROS_PER_MILLI,
            found = analysis.items("found"),
            note = analysis.text("note"),
        )
    }

internal fun List<Analysis>.verdicts(): Map<String, Verdict> =
    associate { it.analyzer to Verdict(it.outcome, it.found) }

internal fun CliktCommand.filesOption() =
    option("--files", help = "A list of files, one a line relative to the worktree, by default the to-do app's").path()

internal fun listed(listing: Path, worktree: Path): List<Path> =
    listing.readLines().map { it.trim() }.filter { it.isNotEmpty() }.map { worktree.resolve(it) }

internal fun pidOf(status: String): String? =
    PID.matchAt(status, 0)?.groupValues?.get(1)

internal fun memoryOf(status: String): Memory =
    MEMORY.find(status)?.destructured?.let { (used, committed, metaspace) -> Memory(used.toInt(), committed.toInt(), metaspace.toInt()) }
        ?: Memory(0, 0, 0)

internal fun collectionMillisOf(status: String): Long =
    COLLECTIONS.findAll(status).sumOf { it.groupValues[1].toLong() }

internal val ANALYZERS = listOf("spotless", "buf", "detekt", "detekt-tr", "lint")

private val PID = Regex("pid (\\d+)")
private val MEMORY = Regex("heap (\\d+) MB used of (\\d+) MB committed, metaspace (\\d+) MB")
private val COLLECTIONS = Regex("collections (\\d+) ms")
private val SETTLE_POLL = Duration.ofMillis(500)
private const val IDLE = " 0 jobs under way"
