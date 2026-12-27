package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class ProjectRun(
    private val machine: Machine,
    private val places: Places
) : CliktCommand(name = "run") {
    private val project by option(help = "The project file").path().required()
    private val stream by option(help = "The stream whose checkout, harness and model to use").required()
    private val tasks by option(help = "Only the tasks with these ids, separated by commas")
    private val arms by option(help = "The arms to run, separated by commas: off, and on with entangler's hooks").default("off,on")
    private val repeats by option(help = "How many times to run the tasks").int().default(1)
    private val gradeOnly by option(help = "Grade the project's commit for each task, with no session").flag()
    private val deferGrading by option(help = "Save each session's change to grade later").flag()
    private val gradePending by option(help = "Grade the changes that were saved").flag()

    override fun help(context: Context): String =
        """
        Runs tasks in a real Gradle project, as it is, in agent sessions with and without entangler, in one checkout.

        The project file names the commit every session starts from, the tasks, the Gradle tasks that grade a change, and the
        streams: one checkout, harness and model each.

        Each session starts from that commit in the stream's checkout, with the repository's own agent instructions, and an
        empty harness home that holds only the sign-in, plus entangler's hooks in the `on` arm. The prompt is the task followed
        by the project's closing text, the same in both arms. The session cannot push or reach GitHub. Afterwards the change is
        graded with the project's own Gradle tasks, each timed. With --defer-grading the change is only saved, and
        --grade-pending grades the saved changes later, so that grading does not run beside other sessions.
        """.trimIndent()

    override fun run() {
        val project = ProjectFile(project, machine.home)
        val stream = project.stream(stream)
        val worktree = project.worktree(stream)
        val environment = machine.environment + project.gradle(stream)
        val wanted = project.tasks.filter { tasks?.split(",")?.contains(it.need("id")) != false }
        project.runs.createDirectories()
        if (gradePending) {
            gradePending(machine, project, stream, worktree, environment, ::echo)
            return
        }
        if (gradeOnly) {
            for (task in wanted) {
                reset(machine, worktree, project.base)
                val checks = grade(machine, project, worktree, environment, task, tests(worktree, task)).child("checks")
                echo("${task.need("id")} " + JsonObject(checks.mapValues { (_, check) -> brief(check.jsonObject) }))
            }
            return
        }
        val cap = project.settings.number("cap") ?: DEFAULT_CAP
        repeat(repeats) {
            for (task in wanted) {
                for (arm in arms.split(",")) {
                    val spent = spent(records(project.results))
                    if (spent >= cap) {
                        throw refusal("stopped: ${dollars(spent)} is already spent, and the cap is ${dollars(cap)}")
                    }
                    session(project, stream, worktree, task, arm)
                }
            }
        }
        reset(machine, worktree, project.base)
    }

    private fun session(project: ProjectFile, stream: JsonObject, worktree: Path, task: JsonObject, arm: String) {
        val harness = project.harness(stream)
        val model = stream.need("model")
        val name = runName(task.need("id"), harness.name, model, arm, machine.now())
        val directory = project.runs.resolve(name)
        directory.resolve("gh").createDirectories()
        reset(machine, worktree, project.base)
        val before = tests(worktree, task)
        val home = directory.resolve("home")
        val given = machine.environment + project.gradle(stream) + offline(directory) +
            harnessHome(home, harness.name, source(harness.name, stream.text("home"), machine.home), arm)
        val environment = given - (WITHHELD + project.settings.texts("withheld_environment")).toSet()
        val untouched = home.listDirectoryEntries().map { it.name }.toSet()
        val words =
            projectWords(words(harness, model, task.need("prompt") + project.closing, worktree.toString(), machine.home), harness.name, project)
        val limit = Duration.ofSeconds(project.settings.number("timeout")?.toLong() ?: DEFAULT_TIMEOUT)
        val ended = machine.session(words, worktree, environment, limit)
        if (home.listDirectoryEntries().map { it.name }.toSet() == untouched) {
            throw refusal(UNTOUCHED + "name its own executable as the stream's command")
        }
        writeTranscript(directory.resolve("transcript.jsonl"), ended.events)
        machine.run(listOf("git", "-C", worktree.toString(), "add", "--all", "--intent-to-add"), null)
        directory.resolve(
            "change.diff"
        ).writeText(machine.run(listOf("git", "-C", worktree.toString(), "diff", "--binary", project.base), null).output)
        val usage = usage(harness.name, ended.events)
        val cost = priced(model, usage.tokens, usage.cost, parsed(places.rates).jsonObject)
        val grade = if (deferGrading) null else grade(machine, project, worktree, environment, task, before)
        val row =
            buildJsonObject {
                put("run", name)
                put("stream", stream.need("name"))
                put("task", task.need("id"))
                put("level", task.need("level"))
                put("kind", task["kind"] ?: JsonNull)
                put("harness", harness.name)
                put("model", model)
                put("arm", arm)
                measures(ended.seconds, cost, usage)
                put("gradle_commands", JsonArray(usage.gradle.map { JsonPrimitive(it.command.takeLast(COMMAND_KEPT)) }))
                ending(ended, usage.turns)
                if (grade == null) {
                    put("deferred", true)
                    put("tests_before", before)
                } else {
                    grade.forEach { (key, value) -> put(key, value) }
                }
                put("entangler", if (arm == "on") inHooks(hookEvents(places, ended.events)) else JsonNull)
            }
        record(project.results, row)
        val took = "${fixed(ended.seconds, 0).padStart(SECONDS_WIDTH)} s  ${dollars(cost).padStart(COST_WIDTH)}"
        val gradle = "gradle ${usage.gradle.size} runs ${fixed(row.number("gradle_seconds") ?: 0.0, 0)} s"
        echo("${name.padEnd(NAME_WIDTH)} $took  $gradle  ${if (grade == null) "to grade" else verdict(grade)}")
    }
}

internal fun projectWords(words: List<String>, harness: String, project: ProjectFile): List<String> {
    val tools = words.map { if (it.startsWith("Bash,Read")) "$it,Skill,Agent,TodoWrite" else it }
    if (harness != "codex" || (project.settings["codex_full_access"] != null && !project.settings.has("codex_full_access"))) {
        return tools
    }
    val at = tools.indexOf("workspace-write")
    return tools.take(at) + "danger-full-access" + tools.subList(at + 1, at + MODEL_WORDS + 1) + tools.drop(at + MODEL_WORDS + SANDBOX_WORDS + 1)
}

internal fun reset(machine: Machine, worktree: Path, base: String) {
    listOf(listOf("reset", "--quiet", "--hard", base), listOf("clean", "--quiet", "-fd")).forEach {
        machine.succeed(listOf("git", "-C", worktree.toString()) + it, null)
    }
}

internal fun tests(worktree: Path, task: JsonObject): Int =
    task.texts("tests").flatMap { sources(worktree, it) }.sumOf { TEST.findAll(it.readText()).count() }

internal fun shape(worktree: Path, task: JsonObject): JsonObject {
    val found = { pair: List<String> -> sources(worktree, pair[0]).any { Regex(pair[1]).containsMatchIn(it.readText()) } }
    val pairs = { key: String -> task.items(key).map { pair -> (pair as JsonArray).map { (it as JsonPrimitive).content } } }
    val missing = pairs("must_match").filterNot(found).map { it[1] }
    val present = pairs("must_not_match").filter(found).map { it[1] }
    val kept = task.texts("must_be_gone").filter { worktree.resolve(it).exists() }
    return buildJsonObject {
        put("shape_passes", missing.isEmpty() && present.isEmpty() && kept.isEmpty())
        putJsonObject("shape_note") {
            put("missing", JsonArray(missing.map(::JsonPrimitive)))
            put("present", JsonArray(present.map(::JsonPrimitive)))
            put("kept", JsonArray(kept.map(::JsonPrimitive)))
        }
    }
}

internal fun grade(
    machine: Machine,
    project: ProjectFile,
    worktree: Path,
    environment: Map<String, String>,
    task: JsonObject,
    before: Int
): JsonObject {
    val shape = shape(worktree, task)
    val after = tests(worktree, task)
    val changed = machine.run(listOf("git", "-C", worktree.toString(), "status", "--porcelain", "--untracked-files=all"), null).output.lines()
    val checks =
        project.checks(task).filter { it.second.isNotEmpty() }.associate { (name, tasks) ->
            val command = GRADLE + listOf("--continue", "--no-watch-fs") + tasks
            val first = machine.timed(command, worktree, environment, GRADLE_LIMIT)
            val ran =
                if (first.code != 0 && first.seconds < TOO_SOON) {
                    machine.pause(BEFORE_AGAIN)
                    machine.timed(command, worktree, environment, GRADLE_LIMIT)
                } else {
                    first
                }
            name to
                buildJsonObject {
                    put("passes", ran.code == 0)
                    put("seconds", rounded(ran.seconds, 1))
                    put("failed", JsonArray(failed(ran.output).map(::JsonPrimitive)))
                    put("note", if (ran.code == 0) "" else ran.output.takeLast(NOTE_KEPT))
                }
        }
    return buildJsonObject {
        shape.forEach { (key, value) -> put(key, value) }
        put("tests_before", before)
        put("tests_after", after)
        put("files_changed", changed.count { it.isNotEmpty() })
        put("checks", JsonObject(checks))
        put("passes", shape.has("shape_passes") && checks.values.all { it.has("passes") })
    }
}

internal fun failing(row: JsonObject): List<String> =
    row.child("checks").filterValues { !it.jsonObject.has("passes") }.keys.toList() +
        if (row.has("shape_passes")) emptyList() else listOf("shape")

internal fun gradePending(
    machine: Machine,
    project: ProjectFile,
    stream: JsonObject,
    worktree: Path,
    environment: Map<String, String>,
    print: (String) -> Unit,
) {
    val graded = records(project.grades).mapNotNull { it.text("run") }.toSet()
    val pending = records(project.results).filter { it.text("run") !in graded && it.text("stream") == stream.need("name") && it.has("deferred") }
    for (row in pending) {
        val run = row.need("run")
        val task = project.tasks.first { it.need("id") == row.need("task") }
        val diff = project.runs.resolve(run).resolve("change.diff")
        reset(machine, worktree, project.base)
        val applied = machine.run(listOf("git", "-C", worktree.toString(), "apply", "--binary", "--whitespace=nowarn", diff.toString()), null)
        val result =
            if (applied.status == 0 || diff.readText().isBlank()) {
                grade(machine, project, worktree, environment, task, row.number("tests_before")?.toInt() ?: 0)
            } else {
                buildJsonObject {
                    put("passes", false)
                    put("apply_error", applied.errors.takeLast(ERROR_KEPT))
                    putJsonObject("checks") {}
                    put("shape_passes", false)
                }
            }
        record(project.grades, JsonObject(result + ("run" to JsonPrimitive(run))))
        print("graded ${run.padEnd(NAME_WIDTH)} ${verdict(result)}")
    }
    reset(machine, worktree, project.base)
}

private fun verdict(graded: JsonObject): String =
    if (graded.has("passes")) "passes" else "FAILS " + failing(graded).joinToString(",")

private fun brief(check: JsonObject): JsonObject =
    JsonObject(check + ("note" to JsonPrimitive(check.text("note").orEmpty().takeLast(BRIEF_NOTE))))

private fun offline(directory: Path): Map<String, String> =
    mapOf(
        "GIT_CONFIG_COUNT" to "1",
        "GIT_CONFIG_KEY_0" to "remote.origin.pushurl",
        "GIT_CONFIG_VALUE_0" to "/dev/null/pushing-is-off-in-evals",
        "GH_CONFIG_DIR" to directory.resolve("gh").toString(),
    )

private fun sources(worktree: Path, path: String): List<Path> {
    val whole = worktree.resolve(path)
    if (whole.isRegularFile()) {
        return listOf(whole)
    }
    return if (whole.exists()) {
        Files.walk(whole).use { files ->
            files.filter { it.isRegularFile() && it.extension in SOURCES }.toList()
        }
    } else {
        emptyList()
    }
}

private val TEST = Regex("^\\s*@(Test|ParameterizedTest)\\b", RegexOption.MULTILINE)
private val WITHHELD = listOf("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN")
private val SOURCES = setOf("kt", "java")
private val GRADLE_LIMIT = Duration.ofHours(2)
private val BEFORE_AGAIN = Duration.ofSeconds(20)
private const val TOO_SOON = 5
private const val DEFAULT_CAP = 1000.0
private const val DEFAULT_TIMEOUT = 3600L
private const val NAME_WIDTH = 70
private const val MODEL_WORDS = 2
private const val SANDBOX_WORDS = 4
private const val COMMAND_KEPT = 300
private const val NOTE_KEPT = 1500
private const val BRIEF_NOTE = 300
private const val ERROR_KEPT = 500
