package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.PrintMessage
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readLines
import kotlin.io.path.readText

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
    val home: Path,
    private val ask: (String) -> String,
    private val launch: () -> Unit,
    private val runner: (List<String>, Path?, String) -> Ran,
    private val http: (URI, String) -> Unit,
    val connect: (List<String>) -> Exchange,
) {
    val launcher: Path = home.resolve("bin/entangle")
    val events: Path = home.resolve("var/log/events.jsonl")

    val files: Path = home.resolve("bench/todo-files.txt")

    val hookUrl: URI by lazy { URI("http://127.0.0.1:${home.resolve("var/port").readText().trim()}/hook/claude") }

    fun start() =
        launch()

    fun requireTelling() {
        if ("mode ON" !in status()) {
            throw PrintMessage(
                "the worker's mode is off, so it would answer nothing: run `bin/entangle mode on` first",
                statusCode = 1,
                printError = true,
            )
        }
    }

    fun status(): String =
        ask("CMD status\n")

    fun run(command: List<String>, directory: Path? = null, input: String = ""): Ran =
        runner(command, directory, input)

    fun succeed(command: List<String>, directory: Path? = null, input: String = ""): String {
        val ran = run(command, directory, input)
        check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
        return ran.output
    }

    fun check(path: Path, content: String): List<Analysis> =
        analysesOf(ask("CHECK ${content.toByteArray().size} $path\n$content"))

    fun analyzers(path: Path, content: String): List<String> {
        val wired = check(path, content).map { it.analyzer }
        return ANALYZERS.filter { it in wired }
    }

    fun settle() {
        while (IDLE !in status()) {
            pause(SETTLE_POLL)
        }
    }

    fun pid(): String =
        pidOf(status()) ?: error("the worker's status names no process")

    fun jdkTools(): Path =
        Path.of(run(listOf("ps", "-o", "comm=", "-p", pid())).output.trim()).parent

    fun memory(): Memory =
        memoryOf(status())

    fun resident(): Int =
        (run(listOf("ps", "-o", "rss=", "-p", pid())).output.trim().toIntOrNull() ?: 0) / KB_PER_MB

    fun collectionMillis(): Long =
        collectionMillisOf(status())

    fun post(event: JsonObject): Double =
        timed { http(hookUrl, event.toString()) }.first
}

internal fun clientOf(installation: Installation): Client {
    val worker = Worker(installation)
    return Client(installation.home, worker::ask, worker::start, { command, directory, input ->
        run(command, directory, input = input)
    }, ::post, ::Served)
}

internal fun analysesOf(reply: String): List<Analysis> =
    Json.parseToJsonElement(reply).jsonObject.items("analyses").filterIsInstance<JsonObject>().map { analysis ->
        Analysis(
            analyzer = analysis.text("analyzer").orEmpty(),
            outcome = analysis.text("outcome").orEmpty(),
            cached = analysis.has("cached"),
            total = analysis.number("totalMicros") / MICROS_PER_MILLI,
            inside = analysis.number("runMicros") / MICROS_PER_MILLI,
            found = analysis.items("found"),
            note = analysis.text("note"),
        )
    }

internal fun List<Analysis>.verdicts(): Map<String, Verdict> =
    associate { it.analyzer to Verdict(it.outcome, it.found) }

internal fun JsonObject.number(key: String): Double =
    (this[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0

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
private const val KB_PER_MB = 1024
