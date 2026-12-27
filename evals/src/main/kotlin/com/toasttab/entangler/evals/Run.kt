package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.varargValues
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.androidSdk
import com.toasttab.entangler.client.copyTree
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.sessionOf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Run(
    private val machine: Machine,
    private val places: Places
) : CliktCommand(name = "run") {
    private val harness by option(help = "The harness to run").choice("claude", "codex").required()
    private val model by option(help = "The models to run each task on").varargValues().required()
    private val tasks by option(help = "Only the tasks with these ids, separated by commas")
    private val levels by option(help = "Only the tasks of these levels, separated by commas: easy, medium, heavy")
    private val arms by option(help = "The arms to run, separated by commas: on, with entangler's hooks, and off").default("on,off")
    private val repeats by option(help = "Sessions per task, model and arm").int().default(1)
    private val home by option(help = "The harness home to take the sign-in from, by default ~/.claude or ~/.codex")
    private val command by option(help = "The harness's own executable, by default the harness's name")
    private val cap by option(help = "Dollars recorded in the results file after which no session starts").double().default(DEFAULT_CAP)
    private val sessionCap by option(help = "Dollars one Claude Code session may spend, by default $DEFAULT_SESSION_CAP").double()
    private val timeout by option(help = "Seconds before a session is ended").int().default(DEFAULT_TIMEOUT)
    private val noGoal by option(help = "Give Claude Code the prompt as it is, not under /goal").flag()

    override fun help(context: Context): String =
        """
        Runs coding tasks on the to-do app in real agent sessions, with and without entangler, and records what each cost.

        Each session gets a fresh copy of regression/todo as its own git repository, already built, and an empty harness home: no
        agent instructions, memories, skills or settings beyond the sign-in, and entangler's hooks in the `on` arm only. Both arms
        get the same prompt, which names no analyzer. Afterwards the copy is graded: `./gradlew check`, the task's acceptance
        test, which the agent never saw, the tests it added, and what entangler finds in the files it changed. One JSON line per
        session goes to evals/var/results.jsonl, and the report command makes the table.

        Sessions cost model usage. The run stops before a session that would start with --cap dollars already spent in this file.
        """.trimIndent()

    override fun run() {
        val asked = Harness(harness, command, !noGoal, sessionCap?.toString() ?: DEFAULT_SESSION_CAP)
        val source = source(harness, home, machine.home)
        val wanted =
            parsed(places.tasks)
                .jsonArray
                .map { it.jsonObject }
                .filter { tasks?.split(",")?.contains(it.need("id")) != false && levels?.split(",")?.contains(it.need("level")) != false }
        template(machine, places)
        repeat(repeats) {
            for (task in wanted) {
                for (model in model) {
                    for (arm in arms.split(",")) {
                        val spent = spent(records(places.results))
                        if (spent >= cap) {
                            throw refusal("stopped: ${dollars(spent)} is already spent, and the cap is ${dollars(cap)}")
                        }
                        session(asked, source, task, model, arm)
                    }
                }
            }
        }
    }

    private fun session(asked: Harness, source: String, task: JsonObject, model: String, arm: String) {
        val name = runName(task.need("id"), harness, model, arm, machine.now())
        val directory = places.runs.resolve(name).createDirectories()
        val repo = directory.resolve("repo")
        val launcher = places.installed.launcher.toString()
        machine.succeed(listOf("cp", "-R", places.template.toString(), repo.toString()), null)
        machine.succeed(GRADLE + "check", repo)
        val home = directory.resolve("home")
        val environment = machine.environment + harnessHome(home, harness, source, arm)
        if (arm == "on") {
            machine.run(listOf(launcher, "sync", repo.toString()), null)
        }
        val given = home.listDirectoryEntries().map { it.name }.toSet()
        val words = words(asked, model, task.need("prompt") + CLOSING, repo.toString(), machine.home)
        val ended = machine.session(words, repo, environment, Duration.ofSeconds(timeout.toLong()))
        if (home.listDirectoryEntries().map { it.name }.toSet() == given) {
            throw refusal(UNTOUCHED + "name its own executable with --command, not a wrapper that sets a home")
        }
        writeTranscript(directory.resolve("transcript.jsonl"), ended.events)
        val usage = usage(harness, ended.events)
        val cost = priced(model, usage.tokens, usage.cost, parsed(places.rates).jsonObject)
        val grade = grade(machine, places, repo, task)
        val row =
            buildJsonObject {
                put("run", name)
                put("task", task.need("id"))
                put("level", task.need("level"))
                put("harness", harness)
                put("model", model)
                put("arm", arm)
                measures(ended.seconds, cost, usage)
                ending(ended, usage.turns)
                grade.forEach { (key, value) -> put(key, value) }
                put("entangler", if (arm == "on") inHooks(hookEvents(places, ended.events)) else JsonNull)
            }
        record(places.results, row)
        val check = if (row.has("check_passes")) "ok" else "FAIL"
        val accepted = if (row.has("accepted")) "True" else "False"
        val took = "${fixed(ended.seconds, 0).padStart(SECONDS_WIDTH)} s  ${dollars(cost).padStart(COST_WIDTH)}"
        val gradle = "gradle ${usage.gradle.size} runs ${fixed(row.number("gradle_seconds") ?: 0.0, 0)} s"
        echo("${name.padEnd(NAME_WIDTH)} $took  check ${check.padEnd(CHECK_WIDTH)} accepted ${accepted.padEnd(ACCEPTED_WIDTH)} $gradle")
        deleteTree(repo.resolve("app/build"))
    }
}

internal fun hookEvents(places: Places, events: List<Timed>): List<JsonObject> =
    sessionOf(events.map { it.event })?.let { Worker(places.installed).eventsOf(it) }.orEmpty()

internal fun template(machine: Machine, places: Places) {
    val template = places.template
    if (template.resolve(".git").exists()) {
        return
    }
    val sdk = androidSdk(machine.environment, machine.home)
    if (!Path.of(sdk).isDirectory()) {
        throw refusal("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
    }
    deleteTree(template)
    copyTree(places.fixture, template, UNCOPIED)
    template.resolve("local.properties").writeText("sdk.dir=$sdk\n")
    git(machine, template, "init", "--quiet", "--initial-branch", "main")
    git(machine, template, "add", "--all")
    git(machine, template, "commit", "--quiet", "--message", "The to-do app")
    git(machine, template, "update-ref", "refs/remotes/origin/main", "HEAD")
    git(machine, template, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    val built = machine.timed(GRADLE + "check", template, machine.environment, GRADLE_LIMIT)
    if (built.code != 0) {
        throw refusal("the to-do app does not pass its own check:\n" + built.output.takeLast(BUILD_OUTPUT_KEPT))
    }
}

internal fun grade(machine: Machine, places: Places, repo: Path, task: JsonObject): JsonObject {
    val check = machine.timed(GRADLE + listOf("--continue", "check"), repo, machine.environment, GRADLE_LIMIT)
    val status = git(machine, repo, "status", "--porcelain", "--untracked-files=all")
    val changed = status.lines().map { it.drop(STATUS_WIDTH) }.filter { it.endsWith(".kt") }
    val tests = changed.filter { "/src/test/" in it && repo.resolve(it).exists() }.sumOf { tests(repo.resolve(it).readText()) }
    val before =
        changed
            .filter { "/src/test/" in it && git(machine, repo, "ls-files", it).isNotEmpty() }
            .sumOf { tests(git(machine, repo, "show", "HEAD:$it")) }
    val directory = repo.resolve("core/src/test/kotlin/com/example/todo/core").createDirectories()
    val accept = task.texts("accept")
    accept.forEach { Files.copy(places.acceptance.resolve("$it.kt"), directory.resolve("$it.kt")) }
    val wanted = accept.flatMap { listOf("--tests", "com.example.todo.core.$it") }
    val accepted = machine.timed(GRADLE + ":core:test" + wanted, repo, machine.environment, GRADLE_LIMIT)
    accept.forEach { directory.resolve("$it.kt").deleteIfExists() }
    val checking = listOf(places.installed.launcher.toString(), "check") + changed.map { repo.resolve(it).toString() }
    val found = if (changed.isEmpty()) "" else machine.run(checking, null).output
    return buildJsonObject {
        put("check_passes", check.code == 0)
        put("check_seconds", rounded(check.seconds, 1))
        put("check_failed_tasks", JsonArray(failed(check.output).map(::JsonPrimitive)))
        put("accepted", accepted.code == 0)
        put("acceptance_note", if (accepted.code == 0) "" else accepted.output.takeLast(NOTE_KEPT))
        put("files_changed", changed.size)
        put("tests_added", tests - before)
        put("entangler_findings", found.lines().count { FINDING.containsMatchIn(it) })
    }
}

internal fun failed(output: String): List<String> =
    FAILED.findAll(output).map { it.groupValues[1] }.toSortedSet().toList()

private fun tests(source: String): Int =
    TEST.findAll(source).count()

private fun git(machine: Machine, directory: Path, vararg words: String): String =
    machine.succeed(listOf("git", "-C", directory.toString(), "-c", "user.name=eval", "-c", "user.email=eval@example.com", *words), null)

internal val GRADLE = listOf("./gradlew", "--console=plain", "-q")

internal const val UNTOUCHED = "the harness left the home it was given untouched, so it ran in another: "
private const val CLOSING = "\n\nWrite unit tests for what you add. The work is done when `./gradlew check` passes."
private val TEST = Regex("^\\s*@Test\\b", RegexOption.MULTILINE)
private val FAILED = Regex("Execution failed for task '([^']+)'")
private val FINDING = Regex("^\\s{4}\\d+:\\d+ ")
private val UNCOPIED = setOf("build", ".gradle", ".kotlin", "local.properties")
private val GRADLE_LIMIT = Duration.ofHours(1)
private const val DEFAULT_CAP = 1000.0
private const val DEFAULT_SESSION_CAP = "15"
private const val DEFAULT_TIMEOUT = 2700
private const val NAME_WIDTH = 52
private const val CHECK_WIDTH = 4
private const val ACCEPTED_WIDTH = 5

internal const val SECONDS_WIDTH = 6

internal const val COST_WIDTH = 8
private const val STATUS_WIDTH = 3
private const val BUILD_OUTPUT_KEPT = 2000
private const val NOTE_KEPT = 600
