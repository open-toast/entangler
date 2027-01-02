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

package com.toasttab.entangler.regression

import com.toasttab.entangler.client.GRADLE
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.remade
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.todoRepository
import com.toasttab.entangler.client.todoSdk
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class Said(
    val outcome: String,
    val note: String,
    val findings: List<String>,
)

internal class Assembled(
    private val facts: List<Pair<String, String>>
) {
    val none: String? = of("none").firstOrNull()
    val origin: String? = of("origin").firstOrNull()
    val entries: List<Path> = (of("boot") + of("entry")).map(Path::of)
    val friends: List<Path> = of("friend").map(Path::of)
    val sources: List<Path> = of("source").map(Path::of)

    private fun of(kind: String): List<String> =
        facts.filter { it.first == kind }.map { it.second }
}

internal class Input(
    val analyzer: String,
    val task: String,
    val checked: Boolean,
    val file: String,
)

internal class Given(
    val libraries: List<Path>,
    val friends: List<Path>,
    val output: Path,
    val sources: List<Path>,
)

internal class Shapes(
    private val temporary: Path,
    private val installation: Installation,
    private val environment: Map<String, String>,
    private val home: String,
) {
    private val worker = Worker(installation)
    private val checkouts: Path = installation.home.resolve("var/regression")
    private val main: Path = checkouts.resolve("todo")
    private val linked: Path = checkouts.resolve("todo-shapes")
    private val asked = mutableMapOf<String, Given>()

    lateinit var worktree: Path
        private set

    /**
     * Fetch the notes test suite's compile dependencies before sync even though the suite stays unbuilt. Sync silently
     * skips jars Gradle hasn't downloaded.
     */
    fun prepare() {
        val sdk = todoSdk(environment, home)
        val fixture = installation.home.resolve("regression/todo")
        remade(fixture, checkouts.resolve("fixture.sha256"), main.resolve(".git")) {
            deleteTree(checkouts)
            todoRepository(fixture, main, sdk) { git(main, it) }
            git(main, listOf("worktree", "add", "--quiet", "-b", "regression", checkouts.resolve("todo-work").toString()))
        }
        if (!linked.exists()) {
            git(main, listOf("worktree", "add", "--quiet", "-B", "shapes", linked.toString()))
        }
        git(linked, listOf("checkout", "--quiet", "--force", "shapes"))
        git(linked, listOf("reset", "--quiet", "--hard", "main"))
        git(linked, listOf("clean", "--quiet", "--force", "-d"))
        linked.resolve("local.properties").writeText("sdk.dir=$sdk\n")
        worktree = linked.toRealPath()
        SUITE_BUILT.forEach { deleteTree(worktree.resolve(it)) }
        gradle(BUILT)
        scripted(FETCHED) { gradle(listOf("--no-configuration-cache", "-I", it.toString(), ":notes:fetched", "-Pcompiles=$SUITE_COMPILE")) }
        worker.start()
        val sync = listOf(installation.launcher.toString(), "sync", worktree.toString())
        run(sync, environment = environment).orFail(sync)
    }

    fun git(directory: Path, words: List<String>) {
        val command = listOf("git", "-C", directory.toString(), "-c", "user.name=entangler", "-c", "user.email=entangler@example.com") + words
        run(command, environment = environment).orFail(command)
    }

    fun gradle(arguments: List<String>) {
        val command = GRADLE + arguments
        val ran = run(command, worktree, environment = environment)
        check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${(ran.output + ran.errors).takeLast(OUTPUT_KEPT)}" }
    }

    fun passes(arguments: List<String>): Boolean =
        run(GRADLE + arguments, worktree, environment = environment).status == 0

    fun check(vararg files: String): Map<String, Map<String, Said>> {
        val printed = worker.launcher("check", *files.map { worktree.resolve(it).toString() }.toTypedArray())
        val said = mutableMapOf<String, MutableMap<String, Said>>()
        var file = ""
        var analyzer = ""
        for (line in printed.lines()) {
            val answered = ANALYZER.matchEntire(line)
            val found = FINDING.matchEntire(line)
            if (found != null) {
                said[file]?.computeIfPresent(analyzer) { _, last -> Said(last.outcome, last.note, last.findings + found.groupValues[1]) }
            } else if (answered != null) {
                analyzer = answered.groupValues[1]
                said[file]?.set(analyzer, Said(answered.groupValues[2], answered.groupValues[3], emptyList()))
            } else if (line.isNotEmpty() && !line.startsWith(" ")) {
                file = line
                said.putIfAbsent(file, mutableMapOf())
            }
        }
        check(files.all { it in said }) { "check did not answer for every file:\n$printed" }
        return said
    }

    fun assembled(file: String, lint: Boolean = false): Assembled {
        val words = listOfNotNull("classpath", worktree.resolve(file).toString(), "lint".takeIf { lint })
        val printed = worker.launcher(*words.toTypedArray())
        val facts = printed.lines().filter { it.startsWith("  ") }.map { it.trim().substringBefore(' ') to it.trim().substringAfter(' ', "") }
        check(facts.isNotEmpty()) { "classpath did not answer for $file:\n$printed" }
        return Assembled(facts)
    }

    fun given(project: String, task: String): Given =
        asked.getOrPut("$project:$task") { ask(project, task) }

    private fun ask(project: String, task: String): Given {
        val written = temporary.resolve("compiler-inputs.txt").createFile()
        try {
            scripted(COMPILER_INPUTS) {
                gradle(listOf("--no-configuration-cache", "-I", it.toString(), "$project:compilerInputs", "-Pcompiles=$task", "-Pinto=$written"))
            }
            val lines = written.readLines().map { it.substringBefore(' ') to Path.of(it.substringAfter(' ')) }
            val of = { kind: String -> lines.filter { it.first == kind }.map { it.second } }
            return Given(of("library"), of("friend"), of("output").single(), of("source"))
        } finally {
            Files.deleteIfExists(written)
        }
    }

    fun resolved(project: String, task: String): List<Path> {
        val written = temporary.resolve("detekt-libraries.txt").createFile()
        try {
            scripted(DETEKT_LIBRARIES) {
                gradle(
                    listOf("--no-configuration-cache", "-I", it.toString(), "$project:detektLibraries", "-Presolves=$task", "-Pinto=$written")
                )
            }
            return written.readLines().map(Path::of)
        } finally {
            Files.deleteIfExists(written)
        }
    }

    fun inputs(): List<Input> {
        var printed = ""
        scripted(ANALYZER_INPUTS) {
            val command = GRADLE + listOf("--no-configuration-cache", "-I", it.toString(), "analyzerInputs")
            val ran = run(command, worktree, environment = environment)
            check(ran.status == 0) {
                "${command.joinToString(" ")} ended with ${ran.status}:\n${(ran.output + ran.errors).takeLast(OUTPUT_KEPT)}"
            }
            printed = ran.output
        }
        return printed
            .lines()
            .filter { it.startsWith(INPUT) }
            .map { it.removePrefix(INPUT).split(' ', limit = INPUT_FIELDS) }
            .map { (analyzer, task, checked, file) -> Input(analyzer, task, checked.toBoolean(), file) }
    }

    private fun scripted(script: String, work: (Path) -> Unit) {
        val written = temporary.resolve("shapes.init.gradle").createFile()
        try {
            written.writeText(script)
            work(written)
        } finally {
            Files.deleteIfExists(written)
        }
    }

    fun sync() {
        run(listOf(installation.launcher.toString(), "sync", worktree.toString()), environment = environment)
    }

    fun stop() {
        ProcessBuilder(installation.launcher.toString(), "stop").inheritIO().start().waitFor()
    }

    fun differences(assembled: Assembled, given: Given): List<String> {
        assembled.none?.let { return listOf("the worker has no classpath for the file: $it") }
        val own = classes(given.output)
        val libraries =
            lacking(given.libraries, assembled.entries, emptySet()).map {
                "Gradle gives the compiler $it, which the worker's classpath lacks"
            }
        val entries =
            lacking(assembled.entries, given.libraries, own).map {
                "the worker's classpath has $it, which Gradle does not give the compiler"
            }
        val befriended = given.friends.filter { it in given.libraries }
        val friends = lacking(befriended, assembled.friends, emptySet()).map { "Gradle names $it a friend, which the worker does not" }
        val friendly = lacking(assembled.friends, given.friends, own).map { "the worker takes $it for a friend, which Gradle does not name" }
        val output =
            listOfNotNull(
                "Gradle compiles into ${named(given.output)}, which is not on the worker's classpath"
                    .takeIf { given.output.isDirectory() && given.output !in assembled.entries }
            )
        val sources =
            given.sources
                .filter { file -> assembled.sources.none(file::startsWith) }
                .map { named(checkNotNull(it.parent)) }
                .distinct()
                .map { "Gradle compiles the files of $it, which is under none of the worker's source directories" }
        return libraries + entries + friends + friendly + output + sources
    }

    fun misplaced(assembled: Assembled, given: Given): String? {
        val mine = assembled.entries.filter { it in given.libraries }
        val theirs = given.libraries.filter { it in mine }
        return mine
            .zip(theirs)
            .firstOrNull { (held, named) -> held != named }
            ?.let { (held, named) -> "the worker's classpath has ${named(held)} where Gradle gives the compiler ${named(named)}" }
    }

    fun unnamed(assembled: Assembled, given: Given): List<String> =
        given.libraries
            .filter { it.startsWith(worktree) && it.exists() && it !in assembled.entries }
            .map { "Gradle gives the compiler ${named(it)}, and the worker's classpath names no such file" }

    private fun lacking(entries: List<Path>, others: List<Path>, own: Set<String>): List<String> {
        val hashes by lazy { others.filter { it.isRegularFile() }.mapTo(mutableSetOf(), ::hash) }
        val local by lazy { others.filter { it.startsWith(worktree) }.flatMapTo(own.toMutableSet(), ::classes) }
        return entries
            .distinct()
            .filter { entry ->
                val held = classes(entry)
                entry !in others &&
                    (held.isNotEmpty() || entry.isRegularFile()) &&
                    !(entry.isRegularFile() && hash(entry) in hashes) &&
                    !(held.isNotEmpty() && local.containsAll(held))
            }
            .map(::named)
    }

    private fun named(path: Path): String =
        when {
            path.startsWith(worktree) -> worktree.relativize(path).toString()
            TRANSFORMED in path.toString() -> "a transform's ${path.toString().substringAfter(TRANSFORMED)}"
            else -> path.fileName.toString()
        }

    private fun classes(entry: Path): Set<String> =
        when {
            entry.isDirectory() ->
                Files.walk(entry).use { walked ->
                    walked.filter { it.toString().endsWith(CLASS) }.map { entry.relativize(it).toString() }.toList().toSet()
                }

            entry.isRegularFile() ->
                ZipFile(entry.toFile()).use { jar ->
                    jar.entries().asSequence().map { it.name }.filter { it.endsWith(CLASS) }.toSet()
                }

            else -> emptySet()
        }

    private fun hash(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
}

private val BUILT =
    listOf(
        ":notes:compileDebugUnitTestKotlin",
        ":notes:generateReleaseRFile",
        ":notes:generateDebugLintModel",
        ":notes:generateDebugUnitTestLintModel",
        ":notes:generateDebugTestFixturesLintModel",
        ":checks:jar",
        ":rules:jar",
        ":agenda:compileTestKotlin",
        ":agenda:generateJvmMainLintModel",
        ":agenda:generateJvmTestLintModel",
        ":clock:generateJvmMainLintModel",
        ":app:generateDebugRFile",
        ":stall:generateHarborDebugRFile",
    )
private val SUITE_BUILT = listOf("notes/build/intermediates/built_in_kotlinc/debugJourneyTest", "notes/build/generated/ksp/debugJourneyTest")
private const val SUITE_COMPILE = "compileDebugJourneyTestKotlin"
private const val OUTPUT_KEPT = 2000
private const val CLASS = ".class"
private const val TRANSFORMED = "/transformed/"
private val ANALYZER = Regex("""  (\S+)\s+(OK|DEGRADED|SKIPPED|FAILED)\s+(?:cached|[\d.]+ ms)\s*(.*)""")
private val FINDING = Regex("""    \d+:\d+ ([^:\s]+):.*""")

private val COMPILER_INPUTS =
    """
    allprojects { project ->
        def named = project.providers.gradleProperty("compiles").orNull
        def into = project.providers.gradleProperty("into").orNull
        project.tasks.register("compilerInputs") {
            dependsOn { project.tasks.getByName(named).sources }
            doLast {
                def compile = project.tasks.getByName(named)
                def lines = []
                compile.libraries.files.each { lines << "library " + it }
                compile.friendPaths.files.each { lines << "friend " + it }
                lines << "output " + compile.destinationDirectory.get().asFile
                compile.sources.files.each { lines << "source " + it }
                new File(into).text = lines.join("\n") + "\n"
            }
        }
    }
    """.trimIndent()

private val DETEKT_LIBRARIES =
    """
    allprojects { project ->
        def named = project.providers.gradleProperty("resolves").orNull
        def into = project.providers.gradleProperty("into").orNull
        project.tasks.register("detektLibraries") {
            dependsOn { project.tasks.getByName(named).libraries }
            doLast {
                new File(into).text = project.tasks.getByName(named).libraries.files.join("\n") + "\n"
            }
        }
    }
    """.trimIndent()

private val FETCHED =
    """
    allprojects { project ->
        def named = project.providers.gradleProperty("compiles").orNull
        project.tasks.register("fetched") {
            doLast {
                project.tasks.getByName(named).libraries.files.size()
            }
        }
    }
    """.trimIndent()

private const val INPUT = "INPUT "
private const val INPUT_FIELDS = 4

private val ANALYZER_INPUTS =
    """
    allprojects { project ->
        project.tasks.register("analyzerInputs") {
            doLast {
                def root = project.rootDir.toPath()
                def reached = [] as Set
                def visit
                visit = { task ->
                    if (reached.add(task)) {
                        task.taskDependencies.getDependencies(task).each { if (it.project == project) { visit(it) } }
                    }
                }
                def check = project.tasks.findByName("check")
                if (check != null) {
                    visit(check)
                }
                def kept = { File file ->
                    file.isFile() && file.toPath().startsWith(root) &&
                        !root.relativize(file.toPath()).any { it.toString() == "build" || it.toString().startsWith(".") }
                }
                project.tasks.each { task ->
                    def type = task.class.name
                    def analyzer = null
                    def files = null
                    if (type == "dev.detekt.gradle.Detekt" || type.startsWith("dev.detekt.gradle.Detekt_")) {
                        analyzer = task.libraries.from.isEmpty() ? "detekt" : "detekt-tr"
                        files = task.source.files
                    } else if (type.startsWith("com.diffplug.gradle.spotless.SpotlessTaskImpl")) {
                        analyzer = "spotless"
                        files = task.target.files
                    } else if (type.startsWith("com.android.build.gradle.internal.lint.AndroidLintAnalysisTask")) {
                        analyzer = "lint"
                        try {
                            files = []
                            task.inputs.files.files.each { given ->
                                if (given.isDirectory() && given.toPath().startsWith(root)) {
                                    given.eachFileRecurse { files << it }
                                } else {
                                    files << given
                                }
                            }
                        } catch (Exception ignored) {
                            files = null
                        }
                    }
                    if (files != null) {
                        files.findAll(kept).each {
                            println "INPUT " + analyzer + " " + project.path + ":" + task.name + " " + reached.contains(task) + " " + root.relativize(it.toPath())
                        }
                    }
                }
            }
        }
    }
    """.trimIndent()
