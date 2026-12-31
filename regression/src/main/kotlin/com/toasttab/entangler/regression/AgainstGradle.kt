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

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.run
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class AgainstGradle(
    private val site: () -> Site
) : CliktCommand(name = "against-gradle") {
    override fun help(context: Context): String =
        """
        What entangler says of a module's files, next to what the repository's own Gradle tasks say of them.

        Writes the scratch file into its module with a problem for detekt, one for detekt with type resolution and one for lint,
        runs the module's tasks for those three through Gradle, and reads the reports they write. Holds when, for the scratch file
        and for every other Kotlin file of the module's main sources, each analyzer of the worker reports the same rules at the
        same places as the task that runs that analyzer, and when the scratch file's three problems are among them. Another
        scratch file passes a property of its own where lint forbids it, which lint tells from what the reference resolves to, and
        both must report it. A third declares a fragment that lint forbids behind a base class of the same file, which both must
        report, and calls a newer platform method behind a version check declared in another file, which neither may. A fourth
        fills a string resource with too few values and gives a library a number it has no name for, which lint tells from the
        module's resources and the library's annotations, and both must report the two. The build's lint also checks test
        sources, so the same holds for lint on a scratch file among the module's tests, and on one among its test fixtures, which
        calls what lint allows only test sources to call. Another among the tests uses the module's resources, which the build's
        lint gives a test only when it reports, and without the module's resource classes: it must say what the build's lint says
        of that file and no more. Lint checks
        resources too, so it also holds for lint on every XML resource of the module's main sources, which are four scratch
        layouts: one with three problems, the same layout for a wide screen with none, one for a wide screen alone, which is
        a problem, and one that names a view of the first layout and a view no layout has. Then holds when the worker's format command leaves an unformatted scratch file as the module's Spotless task
        leaves it. Then holds when the worker says a scratch file that uses what only the debug variant compiles against does
        not compile for release, with the errors the module's release compilation reports, at the same places. Last, gives the
        module's build script a dependency for every variant, after lint last ran, and holds when the worker says the same of a
        scratch file that uses that dependency too, and nothing of its use of it. The build script is put back afterwards.
        Then a scratch file calls what needs a permission the manifest does not ask for and posts a notification: lint must report
        both as the module's lint task does, the second only because the module is an application. The manifest is then given the
        permission, and lint must stop reporting the first before any build has merged the manifest, and report what the lint
        task does once one has.

        Gradle is run only here, to be compared with: the worker never runs it to answer. Builds the to-do app first, which needs
        an Android SDK, and takes as long as those Gradle tasks do.
        """.trimIndent()

    override fun run() {
        val status =
            withTodo(
                site(),
                telling = false,
                scratch =
                MAIN_SCRATCH +
                    TEST_SCRATCH +
                    listOf(Scratch.VARIANT_RELATIVE, Scratch.EDITED_RELATIVE, Scratch.MANIFEST_RELATIVE) +
                    Scratch.LAYOUTS.keys
            ) { prepared ->
                val worktree = prepared.worktree
                val testPath = worktree.resolve(TEST_RELATIVE)
                val launch = { words: List<String> -> prepared.worker.launcher(*words.toTypedArray()) }
                val comparison = GradleComparison(prepared.checks, worktree, launch, { gradle(worktree, it) }) { gradleErrors(worktree, it) }
                worktree.resolve(Scratch.RELATIVE).writeText(Scratch.TYPED_PROBLEMS)
                worktree.resolve(Scratch.REFERENCE_RELATIVE).writeText(Scratch.REFERENCE)
                worktree.resolve(Scratch.SIBLINGS_RELATIVE).writeText(Scratch.SIBLINGS)
                worktree.resolve(Scratch.GIVEN_RELATIVE).writeText(Scratch.GIVEN)
                worktree.resolve(Scratch.ORIGIN_RELATIVE).writeText(Scratch.ORIGIN)
                worktree.resolve(Scratch.FIXTURE_RELATIVE).also { it.parent.createDirectories() }.writeText(Scratch.FIXTURE)
                testPath.parent.createDirectories()
                testPath.writeText(Scratch.PROBLEMS.replace(Scratch.NAME, TEST_NAME))
                worktree.resolve(Scratch.LATE_RELATIVE).writeText(Scratch.LATE)
                Scratch.LAYOUTS.forEach { (layout, content) ->
                    worktree.resolve(layout).also { it.parent.createDirectories() }.writeText(content)
                }
                comparison.analyzers()
                testPath.deleteExisting()
                worktree.resolve(Scratch.LATE_RELATIVE).deleteExisting()
                worktree.resolve(Scratch.REFERENCE_RELATIVE).deleteExisting()
                worktree.resolve(Scratch.SIBLINGS_RELATIVE).deleteExisting()
                worktree.resolve(Scratch.GIVEN_RELATIVE).deleteExisting()
                worktree.resolve(Scratch.ORIGIN_RELATIVE).deleteExisting()
                worktree.resolve(Scratch.FIXTURE_RELATIVE).deleteExisting()
                Scratch.LAYOUTS.keys.forEach { worktree.resolve(it).deleteExisting() }
                comparison.format()
                worktree.resolve(Scratch.RELATIVE).deleteExisting()
                comparison.unbuilt()
                comparison.variant()
                comparison.edited()
                listOf(Scratch.VARIANT_RELATIVE, Scratch.EDITED_RELATIVE).forEach { worktree.resolve(it).deleteIfExists() }
                val manifest = worktree.resolve(Scratch.MANIFEST_FILE)
                val held = manifest.readText()
                try {
                    comparison.manifest()
                } finally {
                    manifest.writeText(held)
                }
            }
        throw ProgramResult(status)
    }
}

internal class GradleComparison(
    private val checks: Checks,
    private val worktree: Path,
    private val launcher: (List<String>) -> String,
    private val gradle: (List<String>) -> String,
    private val failing: (List<String>) -> String,
) {
    fun analyzers() {
        val module = worktree.resolve(MODULE_DIRECTORY)
        val sources = files(module.resolve("src/main"), ".kt")
        val resources = files(module.resolve("src/main/res"), ".xml")
        val written = TASKS.mapValues { (_, task) -> module.resolve(task.report) }
        written.values.forEach { it.deleteIfExists() }
        val printed = gradle(TASKS.values.map { it.name })
        val reports = mutableMapOf<String, Map<String, Set<Finding>>>()
        for ((analyzer, report) in written) {
            if (checks.expect(report.exists(), "Gradle's ${TASKS.getValue(analyzer).name} wrote its report", printed)) {
                reports[analyzer] = if (analyzer == "lint") lintReport(report, worktree, MODULE_DIRECTORY) else detektReport(report, worktree)
            }
        }
        val script = module.resolve(BUILD_SCRIPT)
        val beside = listOf(TEST_RELATIVE, Scratch.LATE_RELATIVE, Scratch.FIXTURE_RELATIVE).map(worktree::resolve)
        val files = sources + beside + listOf(script) + resources
        val said = checked(launcher(listOf("check") + files.map { it.toString() }))
        for ((analyzer, byFile) in reports) {
            val task = TASKS.getValue(analyzer).name
            val what = "$analyzer reports what Gradle's $task does in each of the module's ${sources.size} files"
            val unlike = differing(sources, said, analyzer, byFile)
            checks.expect(unlike.isEmpty(), what, unlike.joinToString("\n"))
        }
        val relative = worktree.relativize(script).toString()
        val analysis = said[relative]?.get("lint") ?: MISSING
        val expected = reports["lint"]?.get(relative).orEmpty()
        val what = "lint reports what Gradle's ${TASKS.getValue("lint").name} does in the module's build script"
        checks.expect(analysis.outcome == "OK" && analysis.findings == expected, what, compared(analysis, expected))
        reports["lint"]?.let { byFile ->
            val unlike = differing(resources, said, "lint", byFile)
            val each = "lint reports what Gradle's ${TASKS.getValue("lint").name} does in each of the module's ${resources.size} resource files"
            checks.expect(unlike.isEmpty(), each, unlike.joinToString("\n"))
        }
        for ((analyzer, rule) in PLANTED) {
            val both = both(reports, said, analyzer, Scratch.RELATIVE, rule)
            checks.expect(both.all { it }, "and both report $rule in the scratch file", both)
        }
        val both = both(reports, said, "lint", TEST_RELATIVE, Scratch.LINT_RULE)
        checks.expect(both.all { it }, "and both report ${Scratch.LINT_RULE} in the scratch file among the tests", both)
        for ((layout, rules) in Scratch.LAYOUT_PLANTED) {
            for (rule in rules) {
                val inLayout = both(reports, said, "lint", layout, rule)
                checks.expect(inLayout.all { it }, "and both report $rule in ${layout.substringAfter("/res/")}", inLayout)
            }
        }
        val referring = both(reports, said, "lint", Scratch.REFERENCE_RELATIVE, Scratch.REFERENCE_RULE)
        checks.expect(referring.all { it }, "and both report ${Scratch.REFERENCE_RULE} in $OWN_PROPERTY", referring)
        val extending = both(reports, said, "lint", Scratch.SIBLINGS_RELATIVE, Scratch.SIBLINGS_RULE)
        checks.expect(extending.all { it }, "and both report ${Scratch.SIBLINGS_RULE} in $OWN_BASE", extending)
        for (rule in Scratch.GIVEN_RULES) {
            val given = both(reports, said, "lint", Scratch.GIVEN_RELATIVE, rule)
            checks.expect(given.all { it }, "and both report $rule in $GIVEN_BESIDE", given)
        }
        reports["lint"]?.let { byFile ->
            val unlike = differing(listOf(worktree.resolve(Scratch.LATE_RELATIVE)), said, "lint", byFile)
            val late = "lint reports what Gradle's ${TASKS.getValue("lint").name} does in $LATE_AMONG"
            checks.expect(unlike.isEmpty(), late, unlike.joinToString("\n"))
        }
        val settled = both(reports, said, "lint", Scratch.LATE_RELATIVE, Scratch.LATE_RULE)
        checks.expect(settled.all { it }, "and both report ${Scratch.LATE_RULE} in $LATE_AMONG", settled)
        reports["lint"]?.let { byFile ->
            val unlike = differing(listOf(worktree.resolve(Scratch.FIXTURE_RELATIVE)), said, "lint", byFile)
            val fixtures = "lint reports what Gradle's ${TASKS.getValue("lint").name} does in the scratch file among the test fixtures"
            checks.expect(unlike.isEmpty(), fixtures, unlike.joinToString("\n"))
        }
        val outside =
            listOf(reports["detekt-tr"]?.get(Scratch.ORIGIN_RELATIVE), said[Scratch.ORIGIN_RELATIVE]?.get("detekt-tr")?.findings)
                .map { found -> found.orEmpty().filter { it.rule == Scratch.ORIGIN_RULE }.map { it.line } }
        val alone = "and both report ${Scratch.ORIGIN_RULE} in $ORIGIN_CALLS, for the second alone"
        checks.expect(outside.all { it == listOf(Scratch.ORIGIN_LINE) }, alone, outside)
    }

    private fun differing(
        files: List<Path>,
        said: Map<String, Map<String, Analysis>>,
        analyzer: String,
        byFile: Map<String, Set<Finding>>,
    ): List<String> =
        files.map { worktree.relativize(it).toString() }.mapNotNull { relative ->
            val analysis = said[relative]?.get(analyzer) ?: MISSING
            val expected = byFile[relative].orEmpty()
            "$relative: ${compared(analysis, expected)}".takeIf { analysis.outcome != "OK" || analysis.findings != expected }
        }

    fun unbuilt() {
        val path = worktree.resolve(Scratch.VARIANT_RELATIVE)
        deleteTree(worktree.resolve(MODULE_DIRECTORY).resolve(RELEASE_CLASSES))
        path.writeText(Scratch.VARIANT)
        val said = launcher(listOf("check", path.toString()))
        val unchecked = "not checked for ${Scratch.VARIANT_TOLD}: " in said && TOLD.find(said) == null
        val what =
            "the worker says it has not checked the file that uses what only debug has for ${Scratch.VARIANT_TOLD} " +
                "while that is not compiled here"
        checks.expect(unchecked, what, said)
        path.deleteExisting()
        val _ = gradle(listOf(Scratch.VARIANT_TASK))
    }

    fun variant() {
        worktree.resolve(Scratch.VARIANT_RELATIVE).writeText(Scratch.VARIANT)
        elsewhere(Scratch.VARIANT_RELATIVE, "the file that uses what only debug has")
    }

    fun edited() {
        val script = worktree.resolve(MODULE_DIRECTORY).resolve(BUILD_SCRIPT)
        val before = script.readText()
        worktree.resolve(Scratch.VARIANT_RELATIVE).deleteIfExists()
        script.writeText(before + Scratch.ADDED)
        try {
            val _ = gradle(listOf(Scratch.VARIANT_TASK))
            val _ = launcher(listOf("sync", worktree.toString()))
            worktree.resolve(Scratch.EDITED_RELATIVE).writeText(Scratch.EDITED)
            elsewhere(Scratch.EDITED_RELATIVE, "after its build script gained a dependency, the file that uses that and what only debug has")
        } finally {
            script.writeText(before)
        }
    }

    private fun elsewhere(relative: String, named: String) {
        val path = worktree.resolve(relative)
        val said = launcher(listOf("check", path.toString()))
        val told = TOLD.findAll(said).map { CompilerError(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3]) }.toSet()
        val printed = failing(listOf(Scratch.VARIANT_TASK))
        val reported = compilerErrors(printed, path)
        val what = "the worker says $named does not compile for ${Scratch.VARIANT_TOLD}, as Gradle's ${Scratch.VARIANT_TASK} does"
        checks.expect(told.isNotEmpty() && told == reported, what, "the worker: ${told.sorted()}, Gradle: ${reported.sorted()}\n$said")
    }

    fun manifest() {
        val path = worktree.resolve(Scratch.MANIFEST_RELATIVE)
        val manifest = worktree.resolve(Scratch.MANIFEST_FILE)
        val task = TASKS.getValue("lint").name
        path.writeText(Scratch.MANIFEST_USES)
        val without = linted(path)
        val reported = lintTask()
        val both =
            listOf(Scratch.PERMISSION_RULE, Scratch.APPLICATION_RULE).all { rule ->
                without.reports(rule) &&
                    reported.any { it.rule == rule }
            }
        val first = "lint reports ${Scratch.PERMISSION_RULE} and ${Scratch.APPLICATION_RULE} in an application's file as Gradle's $task does"
        checks.expect(both && without.outcome == "OK" && without.findings == reported, first, compared(without, reported))
        manifest.writeText(manifest.readText().replace("</manifest>", "${Scratch.PERMISSION}</manifest>"))
        val unmerged = linted(path)
        val after = lintTask()
        val merged = linted(path)
        val gone = !unmerged.reports(Scratch.PERMISSION_RULE) && after.none { it.rule == Scratch.PERMISSION_RULE }
        val second = "once the manifest asks for the permission, lint does not report ${Scratch.PERMISSION_RULE} before a build merges it"
        checks.expect(gone, second, compared(unmerged, after))
        val last = "and reports what Gradle's $task does once one has"
        checks.expect(merged.outcome == "OK" && merged.findings == after && after.isNotEmpty(), last, compared(merged, after))
    }

    private fun linted(path: Path): Analysis =
        checked(launcher(listOf("check", path.toString())))[worktree.relativize(path).toString()]?.get("lint") ?: MISSING

    private fun lintTask(): Set<Finding> {
        val report = worktree.resolve(MODULE_DIRECTORY).resolve(TASKS.getValue("lint").report)
        report.deleteIfExists()
        val _ = gradle(listOf(TASKS.getValue("lint").name))
        return if (report.exists()) lintReport(report, worktree, MODULE_DIRECTORY)[Scratch.MANIFEST_RELATIVE].orEmpty() else emptySet()
    }

    fun format() {
        val path = worktree.resolve(Scratch.RELATIVE)
        path.writeText(Scratch.UNFORMATTED)
        val _ = launcher(listOf("format", path.toString()))
        val formatted = path.readText()
        path.writeText(Scratch.UNFORMATTED)
        val printed = gradle(listOf(Scratch.FORMAT_TASK))
        val what = "the format command leaves an unformatted file as Gradle's ${Scratch.FORMAT_TASK} does"
        checks.expect(path.readText() == formatted && formatted != Scratch.UNFORMATTED, what, printed)
    }
}

internal data class CompilerError(
    val line: Int,
    val column: Int,
    val message: String,
) : Comparable<CompilerError> {
    override fun compareTo(other: CompilerError): Int =
        compareValuesBy(this, other, { it.line }, { it.column }, { it.message })

    override fun toString(): String =
        "$line:$column $message"
}

internal fun compilerErrors(printed: String, file: Path): Set<CompilerError> =
    COMPILER_ERROR
        .findAll(printed)
        .filter { Path.of(it.groupValues[1]) == file }
        .map { CompilerError(it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].trim()) }
        .toSet()

internal fun gradleErrors(worktree: Path, tasks: List<String>): String =
    ran(worktree, tasks).errors.takeLast(GRADLE_OUTPUT_KEPT)

private data class Task(
    val name: String,
    val report: String,
)

internal fun gradle(worktree: Path, tasks: List<String>): String =
    ran(worktree, tasks).output.takeLast(GRADLE_OUTPUT_KEPT)

private fun ran(worktree: Path, tasks: List<String>) =
    run(listOf("./gradlew", "--continue", "--console=plain", "-q") + tasks.map { "${Scratch.MODULE}:$it" }, worktree)

private fun files(directory: Path, suffix: String): List<Path> =
    Files
        .walk(directory)
        .use { paths ->
            paths.filter { it.isRegularFile() && it.toString().endsWith(suffix) }.toList()
        }
        .sortedBy { it.toString() }

private fun compared(analysis: Analysis, expected: Set<Finding>): String =
    "the worker: ${analysis.outcome} ${analysis.findings.sorted()}, Gradle: ${expected.sorted()}"

private fun both(
    reports: Map<String, Map<String, Set<Finding>>>,
    said: Map<String, Map<String, Analysis>>,
    analyzer: String,
    relative: String,
    rule: String,
): List<Boolean> =
    listOf(
        reports[analyzer]?.get(relative).orEmpty().any { it.rule == rule },
        said[relative]?.get(analyzer)?.reports(rule) == true,
    )

private val TASKS =
    mapOf(
        "detekt" to Task("detekt", "build/reports/detekt/detekt.xml"),
        "detekt-tr" to Task("detektDebug", "build/reports/detekt/debug.xml"),
        "lint" to Task("lintDebug", "build/reports/lint-results-debug.xml"),
    )
private val PLANTED = mapOf("detekt" to Scratch.DETEKT_RULE, "detekt-tr" to Scratch.TYPED_RULE, "lint" to Scratch.LINT_RULE)
private val MISSING = Analysis("", "missing", emptySet())
private const val RELEASE_CLASSES = "build/intermediates/built_in_kotlinc/release"
private val MODULE_DIRECTORY = Scratch.SOURCE_DIRECTORY.substringBefore("/src/")
private const val BUILD_SCRIPT = "build.gradle.kts"
private const val TEST_NAME = Scratch.NAME + "Test"
private val TEST_RELATIVE = Scratch.RELATIVE.replace("/src/main/", "/src/test/").replace(Scratch.NAME, TEST_NAME)
private const val OWN_PROPERTY = "the scratch file that refers to its own property"
private const val OWN_BASE = "the scratch file that extends a class of its own"
private const val GIVEN_BESIDE = "the scratch file that uses the module's resources and a library's annotations"
private const val ORIGIN_CALLS = "the scratch file that calls a function of its own source set and one of another module"
private val MAIN_SCRATCH =
    listOf(Scratch.RELATIVE, Scratch.REFERENCE_RELATIVE, Scratch.SIBLINGS_RELATIVE, Scratch.GIVEN_RELATIVE, Scratch.ORIGIN_RELATIVE)
private const val LATE_AMONG = "the scratch file among the tests that uses the module's resources"
private val TEST_SCRATCH = listOf(TEST_RELATIVE, Scratch.LATE_RELATIVE, Scratch.FIXTURE_RELATIVE)
private const val GRADLE_OUTPUT_KEPT = 4000

private val TOLD = Regex("""(?m)^\s+(\d+):(\d+) \S+: does not compile for ${Scratch.VARIANT_TOLD}: (.*)$""")

private val COMPILER_ERROR = Regex("""(?m)^e: file://(\S+?):(\d+):(\d+) (.*)$""")
