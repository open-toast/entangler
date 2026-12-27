package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Worker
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

internal class AgainstGradle : CliktCommand(name = "against-gradle") {
    override fun help(context: Context): String =
        """
        What entangler says of a module's files, next to what the repository's own Gradle tasks say of them.

        Writes the scratch file into its module with a problem for detekt, one for detekt with type resolution and one for lint,
        runs the module's tasks for those three through Gradle, and reads the reports they write. Holds when, for the scratch file
        and for every other Kotlin file of the module's main sources, each analyzer of the worker reports the same rules at the
        same places as the task that runs that analyzer, and when the scratch file's three problems are among them. The build's
        lint also checks test sources, so the same holds for lint on a second scratch file among the module's tests. Then holds
        when the worker's format command leaves an unformatted scratch file as the module's Spotless task leaves it.

        Gradle is run only here, to be compared with: the worker never runs it to answer. Builds the to-do app first, which needs
        an Android SDK, and takes as long as those Gradle tasks do.
        """.trimIndent()

    override fun run() {
        val installation = Installation.current()
        val worker = Worker(installation)
        val todo = Todo(installation)
        val worktree = todo.prepare()
        val path = worktree.resolve(Scratch.RELATIVE)
        val testPath = worktree.resolve(TEST_RELATIVE)
        worker.start()
        todo.refuseChanged(worktree)
        val checks = Checks(::println)
        val comparison = GradleComparison(checks, worktree, { worker.launcher(*it.toTypedArray()) }, { gradle(worktree, it) })
        try {
            path.writeText(Scratch.TYPED_PROBLEMS)
            testPath.parent.createDirectories()
            testPath.writeText(Scratch.PROBLEMS.replace(Scratch.NAME, TEST_NAME))
            comparison.analyzers()
            testPath.deleteExisting()
            comparison.format()
        } finally {
            path.deleteIfExists()
            testPath.deleteIfExists()
        }
        throw ProgramResult(checks.finish())
    }
}

internal class GradleComparison(
    private val checks: Checks,
    private val worktree: Path,
    private val launcher: (List<String>) -> String,
    private val gradle: (List<String>) -> String,
) {
    fun analyzers() {
        val module = worktree.resolve(MODULE_DIRECTORY)
        val sources = kotlinSources(module.resolve("src/main"))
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
        val files = sources + listOf(worktree.resolve(TEST_RELATIVE), script)
        val said = checked(launcher(listOf("check") + files.map { it.toString() }))
        for ((analyzer, byFile) in reports) {
            val differing =
                sources.map { worktree.relativize(it).toString() }.mapNotNull { relative ->
                    val analysis = said[relative]?.get(analyzer) ?: MISSING
                    val expected = byFile[relative].orEmpty()
                    "$relative: ${compared(analysis, expected)}".takeIf { analysis.outcome != "OK" || analysis.findings != expected }
                }
            val task = TASKS.getValue(analyzer).name
            val what = "$analyzer reports what Gradle's $task does in each of the module's ${sources.size} files"
            checks.expect(differing.isEmpty(), what, differing.joinToString("\n"))
        }
        val relative = worktree.relativize(script).toString()
        val analysis = said[relative]?.get("lint") ?: MISSING
        val expected = reports["lint"]?.get(relative).orEmpty()
        val what = "lint reports what Gradle's ${TASKS.getValue("lint").name} does in the module's build script"
        checks.expect(analysis.outcome == "OK" && analysis.findings == expected, what, compared(analysis, expected))
        for ((analyzer, rule) in PLANTED) {
            val both = both(reports, said, analyzer, Scratch.RELATIVE, rule)
            checks.expect(both.all { it }, "and both report $rule in the scratch file", both)
        }
        val both = both(reports, said, "lint", TEST_RELATIVE, Scratch.LINT_RULE)
        checks.expect(both.all { it }, "and both report ${Scratch.LINT_RULE} in the scratch file among the tests", both)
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

private data class Task(
    val name: String,
    val report: String,
)

internal fun gradle(worktree: Path, tasks: List<String>): String =
    run(listOf("./gradlew", "--continue", "--console=plain", "-q") + tasks.map { "${Scratch.MODULE}:$it" }, worktree)
        .output
        .takeLast(GRADLE_OUTPUT_KEPT)

private fun kotlinSources(directory: Path): List<Path> =
    Files.walk(directory).use { paths ->
        paths.filter { it.isRegularFile() && it.toString().endsWith(".kt") }.toList()
    }.sortedBy { it.toString() }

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
private val MODULE_DIRECTORY = Scratch.SOURCE_DIRECTORY.substringBefore("/src/")
private const val BUILD_SCRIPT = "build.gradle.kts"
private const val TEST_NAME = Scratch.NAME + "Test"
private val TEST_RELATIVE = Scratch.RELATIVE.replace("/src/main/", "/src/test/").replace(Scratch.NAME, TEST_NAME)
private const val GRADLE_OUTPUT_KEPT = 4000
