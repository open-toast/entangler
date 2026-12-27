package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.math.abs

internal class Judging : OptionGroup() {
    val judge by option(help = "The Claude Code model that judges every change").required()
    val pass by option(help = "The number of this pass over the sessions. A second pass tells how much the judge disagrees with itself")
        .int()
        .default(1)
    val limit by option(help = "Judge at most this many changes").int()
    val home by option(help = "The Claude Code home to take the sign-in from, by default ~/.claude")
    val command by option(help = "Claude Code's own executable, by default claude")
}

internal class Change(
    val run: String,
    val prompt: String?,
    val diff: () -> String,
)

internal typealias Seat = (Change, (Path) -> JsonObject) -> JsonObject

internal class Quality(
    private val machine: Machine,
    private val places: Places
) : CliktCommand(name = "quality") {
    private val judging by Judging()
    private val threads by option(help = "How many changes are judged at once").int().default(DEFAULT_THREADS)

    override fun help(context: Context): String =
        """
        Has one model judge the quality of what each session on the to-do app changed, from the task, the diff and the code.

        $JUDGED The code is a copy of the session's kept workspace in a directory whose name tells nothing, and the diff is that of
        the workspace against its first commit, with the files the session added. One JSON line per judged change goes to
        evals/var/quality.jsonl, and the report command adds a table from it.

        $REPEATED
        """.trimIndent()

    override fun run() {
        if (!places.results.exists()) {
            throw refusal("no results at ${places.results}")
        }
        val prompts = parsed(places.tasks).jsonArray.map { it.jsonObject }.associate { it.need("id") to it.need("prompt") }
        val changes =
            ran(records(places.results)).mapNotNull { row ->
                val repo = places.runs.resolve(row.need("run")).resolve("repo")
                Change(row.need("run"), prompts[row.need("task")]) { change(machine, repo) }.takeIf { repo.resolve(".git").exists() }
            }
        val neutral = Files.createTempDirectory("judged")
        try {
            val seats = List(threads) { copied(machine, places.runs, neutral.resolve("$it").createDirectories()) }
            judge(machine, judging, places.quality, changes, seats) { echo(it) }
        } finally {
            deleteTree(neutral)
        }
    }
}

internal class ProjectQuality(
    machine: Machine
) : ProjectCommand(machine, "quality") {
    private val judging by Judging()
    private val checkouts by option(
        "--checkout",
        help = "A directory with the project's files at the commit the sessions started from. Each one given seats one judge at a time"
    ).path().multiple(required = true)

    override fun help(context: Context): String =
        """
        Has one model judge the quality of what each session in a project changed, from the task, the diff and the code.

        $JUDGED The diff is the `change.diff` the run saved for the session. It is applied to a directory named by --checkout
        while the judge reads there, and taken out again afterwards. Any plain copy of the project at the commit the sessions
        started from will do, with nothing in it that tells of an arm, a model or a check. One JSON line per judged change goes
        to `quality.jsonl` beside the project's results, and the report command adds a table from it.

        $REPEATED
        """.trimIndent()

    override fun run() {
        val project = project()
        if (!project.results.exists()) {
            throw refusal("no results at ${project.results}")
        }
        val prompts = project.tasks.associate { it.need("id") to it.need("prompt") }
        val changes =
            ran(records(project.results)).mapNotNull { row ->
                val diff = project.runs.resolve(row.need("run")).resolve("change.diff")
                Change(row.need("run"), prompts[row.need("task")]) { diff.readText() }.takeIf { diff.exists() }
            }
        val seats = checkouts.map { real(it) }
        seats.firstOrNull { !it.isDirectory() }?.let { throw refusal("no checkout at $it") }
        judge(machine, judging, project.quality, changes, seats.map { applied(machine, it, project.runs) }) { echo(it) }
    }
}

internal fun copied(machine: Machine, runs: Path, directory: Path): Seat =
    { change, judged ->
        val code = directory.resolve("todo")
        val copy = listOf("cp", "-R", runs.resolve(change.run).resolve("repo").toString(), code.toString())
        machine.run(copy, null).orFail(copy)
        try {
            judged(code)
        } finally {
            deleteTree(code)
        }
    }

internal fun applied(machine: Machine, checkout: Path, runs: Path): Seat =
    { change, judged ->
        val diff = runs.resolve(change.run).resolve("change.diff")
        if (diff.readText().isBlank()) {
            judged(checkout)
        } else {
            val git = listOf("git", "-C", checkout.toString(), "apply")
            val apply = git + listOf("--whitespace=nowarn", diff.toString())
            machine.run(apply, null).orFail(apply)
            try {
                judged(checkout)
            } finally {
                if (machine.run(git + listOf("-R", "--whitespace=nowarn", diff.toString()), null).status != 0) {
                    throw refusal("stopped: could not take the change of ${change.run} out of $checkout again")
                }
            }
        }
    }

internal fun judge(machine: Machine, judging: Judging, grades: Path, changes: List<Change>, seats: List<Seat>, print: (String) -> Unit) {
    val done = records(grades).filter { it.number("pass")?.toInt() == judging.pass }.mapNotNull { it.text("run") }.toSet()
    val pending = changes.filter { it.run !in done }.let { waiting -> judging.limit?.let { waiting.take(it) } ?: waiting }
    if (pending.isEmpty()) {
        return
    }
    val scratch = Files.createTempDirectory("judge")
    val pool = Executors.newFixedThreadPool(seats.size)
    val writing = Any()
    try {
        val home = harnessHome(scratch.resolve("home"), "claude", source("claude", judging.home, machine.home), "off")
        val environment = machine.environment + home
        val words = judgeWords(judging.command, judging.judge)
        val working =
            seats.mapIndexed { index, seat ->
                pool.submit {
                    for (change in pending.filterIndexed { place, _ -> place % seats.size == index }) {
                        try {
                            val line = seat(change) { grade(machine, judging, words, it, environment, change) }
                            synchronized(writing) {
                                record(grades, line)
                                val cost = line.number("cost_usd")?.let(::dollars) ?: "n/a"
                                print("${change.run.padEnd(NAME_WIDTH)} overall ${line.number("overall")?.fixed(0)}  $cost")
                            }
                        } catch (failed: IllegalStateException) {
                            synchronized(writing) { print("FAILED ${change.run}: ${failed.message.orEmpty().take(FAILURE_KEPT)}") }
                        }
                    }
                }
            }
        try {
            working.forEach { it.get() }
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        }
    } finally {
        pool.shutdownNow()
        deleteTree(scratch)
    }
}

internal fun judgeWords(command: String?, model: String): List<String> =
    listOf(command ?: "claude", "-p", "--model", model, "--tools", JUDGE_TOOLS, "--allowedTools", JUDGE_TOOLS, "--strict-mcp-config") +
        listOf("--system-prompt", RUBRIC + CHECKOUT_NOTE, "--output-format", "json")

internal fun judgeInput(prompt: String, diff: String): String =
    "TASK\n$prompt\n\nDIFF\n${diff.take(DIFF_LIMIT)}"

internal fun scores(reply: String): JsonObject {
    val found = if ("{" in reply && "}" in reply) reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1) else ""
    val scores =
        runCatching { Json.parseToJsonElement(found) }.getOrNull() as? JsonObject
            ?: error("no JSON object in the reply: ${reply.take(REPLY_KEPT)}")
    val whole = { key: String -> (scores[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull() }
    check(SCORED.all { whole(it) in SCALE }) { "score out of range: $scores" }
    return scores
}

internal fun qualityReport(rows: List<JsonObject>, grades: List<JsonObject>, model: (JsonObject) -> String): String {
    val sessions = rows.associateBy { it.need("run") }
    val passes = grades.filter { it.text("run") in sessions }.groupBy { it.number("pass")?.toInt() }
    val first = passes[1].orEmpty()
    if (first.isEmpty()) {
        return ""
    }
    val cells =
        first.groupBy { grade ->
            val row = sessions.getValue(grade.need("run"))
            model(row) to row.need("arm")
        }
    val each =
        cells.toSortedMap(compareBy({ it.first }, { ARMS.keys.indexOf(it.second) })).map { (cell, group) ->
            listOf(cell.first, ARMS[cell.second] ?: cell.second, group.map(::score).average().fixed(1)) +
                SCORED.map { key -> group.mapNotNull { it.number(key) }.average().fixed(2) } +
                listOf(group.size, group.sumOf { it.number("suppressions")?.toInt() ?: 0 })
        }
    val second = passes[2].orEmpty().associateBy { it.need("run") }
    val twice = first.mapNotNull { grade -> second[grade.need("run")]?.let { abs(score(grade) - score(it)) } }
    val disagreement =
        if (twice.isEmpty()) {
            emptyList()
        } else {
            val apart = twice.average().fixed(1)
            val over = "on average over ${twice.size} graded twice"
            listOf("", "Judge disagreement: a session's quality score differs by $apart between two passes, $over.")
        }
    return "\nQuality of each change, out of 100, and its parts from 1 to 5, as a model judged them from the task, the diff and the code:\n\n" +
        (tableLines(HEADER, each) + disagreement).joinToString("") { "$it\n" }
}

private fun grade(
    machine: Machine,
    judging: Judging,
    words: List<String>,
    code: Path,
    environment: Map<String, String>,
    change: Change,
): JsonObject {
    val prompt = change.prompt ?: error("its task is not in the tasks file")
    val diff = change.diff()
    val ran = machine.fed(words, code, environment, judgeInput(prompt, diff), JUDGE_LIMIT)
    check(ran.status == 0) { "the judge ended with ${ran.status}: ${ran.errors.takeLast(FAILURE_KEPT)}" }
    val reply =
        runCatching { Json.parseToJsonElement(ran.output) }.getOrNull() as? JsonObject
            ?: error("the judge did not print JSON: ${ran.output.take(REPLY_KEPT)}")
    val scores = scores(reply.text("result").orEmpty())
    return buildJsonObject {
        put("run", change.run)
        put("pass", judging.pass)
        put("judge", judging.judge)
        put("access", "checkout")
        put("diff_bytes", diff.length)
        put("truncated", diff.length > DIFF_LIMIT)
        put("cost_usd", reply.number("total_cost_usd"))
        SCORED.forEach { put(it, scores.getValue(it)) }
        put("suppressions", scores.number("suppressions")?.toInt() ?: 0)
        put("defect", scores.text("defect").orEmpty())
        put("reason", scores.text("reason").orEmpty())
    }
}

private fun score(grade: JsonObject): Double =
    (DIMENSIONS.mapNotNull { grade.number(it) }.average() - SCALE.first) / (SCALE.last - SCALE.first) * HUNDRED

internal const val QUALITY = "quality.jsonl"

internal const val DIFF_LIMIT = 400_000

internal const val CHECKOUT_NOTE =
    "\n\nThe working directory is a checkout of the codebase with this change applied. Before scoring, read what you need with your " +
        "tools: the changed files in full, the code they call, their callers, and neighboring code for the conventions in use. Do not " +
        "run anything and do not change any file."

internal val RUBRIC: String = Judging::class.java.getResource("rubric.txt")?.readText()?.trimEnd('\n') ?: error("no rubric")
private val DIMENSIONS = listOf("correctness", "completeness", "idiom", "scope", "tests")
private val SCORED = DIMENSIONS + "overall"
private val SCALE = 1..5
private val ARMS = mapOf("on" to "with", "off" to "without")
private val HEADER =
    listOf("Model", "Entangler", "Quality", "Correctness", "Completeness", "Idiom", "Scope", "Tests", "Overall", "Sessions graded") +
        listOf("Suppressions added")
private val JUDGE_LIMIT = Duration.ofMinutes(30)
private const val JUDGE_TOOLS = "Read,Grep,Glob"
private const val JUDGED =
    "The judge is Claude Code on the model named by --judge, with an empty home that holds only the sign-in and tools that only\n" +
        "        read. It is given the task and the diff, and works in the code with the change applied. It is never told the arm, the\n" +
        "        model that wrote the change or what the checks said."
private const val REPEATED =
    "Judging costs model usage. A session already judged in the pass is skipped, so the command can be repeated."
private const val DEFAULT_THREADS = 3
private const val HUNDRED = 100.0
private const val NAME_WIDTH = 70
private const val FAILURE_KEPT = 200
private const val REPLY_KEPT = 200
